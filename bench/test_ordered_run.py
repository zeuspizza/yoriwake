"""The ordered run: which rows get one, what it makes of two runs' times, and that nothing it finds is
read as a missed failure.

    python3 bench/test_ordered_run.py
"""

import copy
import os
import sys
import tempfile
from types import SimpleNamespace

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import assert_recall  # noqa: E402
import corpus_state  # noqa: E402
import cost  # noqa: E402
import merge  # noqa: E402
import ordered_run  # noqa: E402
import run  # noqa: E402
import sweep_data  # noqa: E402


def fail(message):
    print(f"  FAIL: {message}")
    return 1


def _line(cls, name, result, start, end, task=":a:test", above=()):
    return "\t".join([task, cls, *above, f"{name}()", name, result, str(start), str(end)]) + "\n"


def _times(*lines):
    with tempfile.TemporaryDirectory() as root:
        path = os.path.join(root, "x")
        with open(path, "w", encoding="utf-8") as handle:
            handle.writelines(lines)
        return sweep_data.read_test_times(path, "a:test")


def _key(test):
    return run.method_key(*test[:3])


def case_only_a_narrowed_edit_of_the_shared_arm_that_broke_a_test_is_run():
    problems = 0
    narrowed = {"notes": {"outcome": "narrowed"}}
    for paired, broken, decisions, wanted in (
            (False, {1}, narrowed, True), (True, {1}, narrowed, False), (False, set(), narrowed, False),
            (False, {1}, {"notes": {"outcome": "full-run"}}, False), (False, {1}, None, False)):
        if ordered_run.is_for(paired, broken, decisions) is not wanted:
            problems += fail(f"paired {paired}, broke {broken}, decided {decisions}: not {wanted}")
    # `main` has no test of its own: what it hands on, and that nothing of it runs without the option.
    with open(run.__file__, encoding="utf-8") as handle:
        source = handle.read()
    for needed in ("args.ordered and ordered_run.is_for(paired_row is not None, broken, decisions)",
                   "            tree_restored = bool(missed)\n            if missed:\n                if not restore(checkout):",
                   "([sweep_data.TEST_TIMES_ASKED] if args.ordered and not maven else [])",
                   "if args.ordered and snapshot is not None else None)",
                   "ordered_run.why_not(maven, tree_restored, elapsed, selected_seconds, timed_out)",
                   "known = set(induced) | set(full_failed)"):
        if source.count(needed) != 1:
            problems += fail(f"run.py holds {needed!r} {source.count(needed)} times, not once")
    return problems


def case_a_class_s_set_up_is_in_both_times():
    """A class starts before its set-up: with the breaking class first, its set-up is still waited for."""
    default = _times(_line("p.A", "a", "SUCCESS", 5000, 6000), "\t".join([":a:test", "p.A", "A", "p.A", "CLASS", "1000", "6000"]) + "\n",
                     "\t".join([":a:test", "p.B", "B", "p.B", "CLASS", "6000", "36100"]) + "\n",
                     _line("p.B", "breaks", "FAILURE", 36_000, 36_100))
    ordered = _times("\t".join([":a:test", "p.B", "B", "p.B", "CLASS", "0", "30100"]) + "\n",
                     _line("p.B", "breaks", "FAILURE", 30_000, 30_100), _line("p.A", "a", "SUCCESS", 34_000, 35_000))
    block = ordered_run.compare(default, ordered, {("p.B", "breaks")}, set(), _key, "fail-fast", 1.0)
    if block["first_failure_seconds"] != {"default": 35.1, "ordered": 30.1} or block["ran_only_default"] \
            or block["ran_only_ordered"]:
        return fail(f"two runs with 30 s of set-up: {block}")
    return 0


def case_a_row_the_run_is_for_says_why_it_was_not_made_and_never_loses_the_row():
    problems = 0
    asked = dict(maven=False, tree_restored=False, elapsed=60, selected_seconds=30)
    if ordered_run.why_not(**asked) is not None:
        problems += fail(f"a plain row is not run: {ordered_run.why_not(**asked)}")
    for change, word in (({"maven": True}, "Maven"), ({"tree_restored": True}, "edit back"),
                         ({"elapsed": 180 * 60 - 59}, "no time"), ({"timed_out": True}, "own time limit")):
        if word not in (ordered_run.why_not(**{**asked, **change}) or ""):
            problems += fail(f"{change} is run, or for another reason not: {ordered_run.why_not(**{**asked, **change})}")
    made = []

    def execute():
        made.append(1)
        return {"status": "ran"}

    def broken():
        raise OSError("disk full")

    def gone():
        raise SystemExit("the map could not be put back")

    for is_for, why, run_it, wanted in ((False, None, execute, {}), (False, "a reason", broken, {}),
                                        (True, "a reason", execute,
                                         {"ordered": {"status": "not-run", "why": "a reason"}}),
                                        (True, None, broken, {"ordered": {"status": "failed", "why": "OSError"}}),
                                        (True, None, gone, {"ordered": {"status": "failed", "why": "SystemExit"}}),
                                        (True, None, execute, {"ordered": {"status": "ran"}})):
        if ordered_run.field(is_for, why, run_it) != wanted:
            problems += fail(f"a row {is_for}, {why!r} gave {ordered_run.field(is_for, why, run_it)}")
    if len(made) != 1:
        problems += fail(f"{len(made)} runs were made for the one row that asked for one")
    return problems


def case_the_time_is_from_the_first_test_to_the_first_failure_of_the_edit():
    """Over every test JVM, never the build's start; a test failing before the edit is not one of them."""
    problems = 0
    default = _times(_line("p.A", "slow", "SUCCESS", 1000, 9000), _line("p.Old", "red", "FAILURE", 1000, 1100),
                     _line("p.B", "breaks", "FAILURE", 9000, 9500), _line("p.C", "breaks", "FAILURE", 9000, 9400),
                     _line("p.Z", "other", "FAILURE", 0, 1, task=":b:test"))
    ordered = _times(_line("p.B", "breaks", "FAILURE", 50_000, 50_250), _line("p.C", "breaks", "SUCCESS", 50_300, 50_400),
                     _line("p.A", "slow", "SUCCESS", 50_400, 58_000), _line("p.Old", "red", "FAILURE", 50_000, 50_010))
    broken = {("p.B", "breaks"), ("p.C", "breaks")}
    block = ordered_run.compare(default, ordered, broken, {("p.Old", "red")}, _key, "fail-fast", 12.5)
    wanted = {"status": "ran", "order": "fail-fast", "seconds": 12.5,
              "first_failure_seconds": {"default": 8.4, "ordered": 0.25}, "ran_only_default": [],
              "ran_only_ordered": [], "not_shown": ["p.C::breaks"], "shown_only_ordered": [],
              "failed_only_ordered": []}
    if block != wanted:
        problems += fail(f"the two runs read as {block}")
    more = ordered_run.compare(default, ordered[1:], broken, set(), _key, "fail-fast", 1.0)
    if more["ran_only_default"] != ["p.B::breaks"] or more["first_failure_seconds"]["ordered"] is not None \
            or more["not_shown"] != ["p.B::breaks", "p.C::breaks"]:
        problems += fail(f"a run without the breaking test: {more}")
    for one, other in ((None, ordered), (default, None), (default, [])):
        if ordered_run.compare(one, other, broken, set(), _key, None, 1.0)["status"] != "no-times":
            problems += fail("a run without a time for any test was compared")
    return problems


def case_every_failure_only_the_ordered_run_had_is_named():
    """Neither the edit's own, nor one the unmodified suite has, nor one both runs had."""
    names = [f"t{n}" for n in range(7)]
    default = _times(*(_line("p.A", name, "SUCCESS", 0, 1) for name in names), _line("p.A", "both", "FAILURE", 0, 1),
                     _line("p.A", "edit", "SUCCESS", 0, 1), _line("p.A", "old", "SUCCESS", 0, 1))
    ordered = _times(*(_line("p.A", name, "FAILURE", 0, 1) for name in (*names, "both", "edit", "old")))
    block = ordered_run.compare(default, ordered, {("p.A", "edit")}, {("p.A", "edit"), ("p.A", "old")}, _key,
                                "fail-fast", 1.0)
    if block["failed_only_ordered"] != [f"p.A::{name}" for name in names] \
            or block["shown_only_ordered"] != ["p.A::edit"]:
        return fail(f"the failures of the ordered run alone: {block}")
    return 0


def case_a_line_without_both_times_is_no_time():
    problems = 0
    if _times(_line("p.A", "a", "SUCCESS", 1, "x")) is not None:
        problems += fail("a line without an end was read")
    if sweep_data.read_test_times("/nowhere/at/all", ":a:test") is not None:
        problems += fail("no file read as a run of no test")
    nested = _times(_line("p.A", "a", "SUCCESS", 1, 2, above=("Inner", "b(int)")))
    if nested != [(("p.A", ("Inner", "b(int)"), "a()", "a", "SUCCESS"), 1, 2)]:
        problems += fail(f"a test below a template read as {nested}")
    return problems


def case_the_plugin_says_whether_it_ordered_the_task():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        log = os.path.join(root, "log")
        for text, wanted in (
                ("[yoriwake] :a:test fail-fast order: the JUnit Jupiter tests that reach the change ran first\n", "fail-fast"),
                ("[yoriwake] :a:test fail-fast order off: this run does not narrow\n", "off: this run does not narrow"),
                ("[yoriwake] :a:testMore fail-fast order: x\n[yoriwake] :b:test fail-fast order: x\n", None)):
            with open(log, "w", encoding="utf-8") as handle:
                handle.write(text)
            if ordered_run.order_said(log, "a:test") != wanted:
                problems += fail(f"{text!r} read as {ordered_run.order_said(log, 'a:test')!r}")
    return problems


def _row(index, default=None, ordered=None, **block):
    row = {"target": f"T{index}", "kind": "body", "index": index, "status": "checked", "missed": [],
           "induced": ["p.A::a"], "full_failures": 1, "selected_distinct": 3, "full_distinct": 9,
           "decision_outcome": "narrowed", "selected_seconds": 20.0, "full_seconds": 60.0, "gate_seconds": 5.0}
    if default is not None or block:
        row["ordered"] = {"status": "ran", "order": "fail-fast", "seconds": 22.0,
                          "first_failure_seconds": {"default": default, "ordered": ordered},
                          "ran_only_default": [], "ran_only_ordered": [], "not_shown": [],
                          "shown_only_ordered": [], "failed_only_ordered": [], **block}
    return row


def case_the_figure_times_only_what_was_ordered_and_names_what_the_order_changed():
    problems = 0
    files = {"okio": {"mutations": [_row(0, 10.0, 1.0), _row(1, 4.0, 5.0, not_shown=["p.A::a"], failed_only_ordered=["p.D::d"]), _row(2)]},
             "moshi": {"mutations": [_row(0, 8.0, 0.8), _row(1, 1.0, 0.0, order="off: no Jupiter"),
                                     _row(2, None, 3.0, shown_only_ordered=["p.B::b"]),
                                     _row(3, 0.0, 1.0, ran_only_ordered=["p.C::c"]),
                                     {**_row(4), "ordered": {"status": "not-run", "why": "a Maven project"}},
                                     {**_row(5), "ordered": {"status": "stalled", "seconds": 600}},
                                     {**_row(6), "ordered": {"status": "timed-out", "seconds": 603}},
                                     {**_row(7), "ordered": {"status": "timed-out", "seconds": 602}}]}}
    figure = ordered_run.figure(files)
    wanted = {"rows": 10, "not_run": {"not-run (a Maven project)": 1, "stalled": 1}, "timed_out": {"moshi": 2},
              "orders": {"fail-fast": 5, "off: no Jupiter": 1}, "timed_rows": 3, "timed_projects": 2,
              "default_seconds_median": 8.0, "ordered_seconds_median": 1.0, "ratio_median": 0.1,
              "sooner": 2, "later": 1, "not_shown": {"okio": [["T1", ["p.A::a"]]]},
              "shown_only_ordered": {"moshi": [["T2", ["p.B::b"]]]},
              "failed_only_ordered": {"okio": [["T1", ["p.D::d"]]]}, "ran_other_tests": {"moshi": ["T3"]}}
    if figure != wanted:
        problems += fail(f"the figure is {figure}")
    # A results file from before the field: the row is timed as ever.
    older = _row(0, 10.0, 1.0)
    del older["ordered"]["failed_only_ordered"]
    found = ordered_run.figure({"okio": {"mutations": [older]}})
    if (found["timed_rows"], found["failed_only_ordered"], found["timed_out"]) != (1, {}, {}):
        problems += fail(f"a row without the field gave {found}")
    empty = ordered_run.figure({"okio": {"mutations": [_row(0)]}})
    if empty["rows"] or empty["ratio_median"] is not None:
        problems += fail(f"rows without an ordered run gave {empty}")
    return problems


def case_no_recall_figure_moves_with_what_the_ordered_run_found():
    """Every reader of a miss, over the same rows with the worst an ordered run can say and without."""
    problems = 0
    plain = [_row(n) for n in range(3)]
    loud = copy.deepcopy(plain)
    for row in loud:
        row["ordered"] = _row(0, 9.0, None, not_shown=["p.A::a"], ran_only_default=["p.A::a"])["ordered"]
    for name, reader in (("merge.recall", merge.recall), ("merge.unstable", merge.unstable),
                         ("corpus_state.miss_was_possible", lambda rows: [corpus_state.miss_was_possible(r) for r in rows]),
                         ("assert_recall.narrowed_at_all", lambda rows: [assert_recall.narrowed_at_all(r) for r in rows])):
        if reader(plain) != reader(loud):
            problems += fail(f"{name} reads the ordered run: {reader(plain)} became {reader(loud)}")
    if cost.row_cost(loud[0]) - cost.row_cost(plain[0]) != 22.0:
        problems += fail("the ordered run's own cost is in no report of what a sweep took")
    return problems


def case_the_ordered_run_starts_from_the_rows_map_and_leaves_the_one_it_found():
    """`run.run_in_order` with a build that writes into the map: the flag and the times are asked for,
    the map is the row's at its start and afterwards what the row's other runs left."""
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        started, live, scratch = (os.path.join(root, name) for name in ("backup", "map", "scratch"))
        for path, text in ((started, "at the row's start"), (live, "after its runs")):
            os.makedirs(path)
            with open(os.path.join(path, "m"), "w", encoding="utf-8") as handle:
                handle.write(text)
        os.makedirs(scratch)
        # Gradle's record of the classes that failed last, here those this edit broke.
        binary = os.path.join(root, "a", "build", "test-results", "test", "binary")
        selected = os.path.join(scratch, "selected.log")
        with open(selected + sweep_data.TEST_TIMES_SUFFIX, "w", encoding="utf-8") as handle:
            handle.write(_line("p.A", "a", "FAILURE", 0, 7000))
        seen = {}

        def build(code, said=""):
            os.makedirs(binary, exist_ok=True)
            with open(os.path.join(binary, "results.bin"), "w", encoding="utf-8") as handle:
                handle.write("this edit's failures")

            def gradle(checkout, project, arguments, log, timeout=None):
                seen["timeout"] = timeout
                seen["arguments"] = arguments
                seen["handed"] = os.path.exists(binary)
                seen["map"] = open(os.path.join(live, "m"), encoding="utf-8").read()
                with open(os.path.join(live, "m"), "w", encoding="utf-8") as handle:
                    handle.write("the ordered run's")
                with open(log, "w", encoding="utf-8") as handle:
                    handle.write("[yoriwake] :a:test fail-fast order: x\n" + said)
                with open(log + sweep_data.TEST_TIMES_SUFFIX, "w", encoding="utf-8") as handle:
                    handle.write(_line("p.A", "a", "FAILURE", 100, 400))
                return code, 3.5
            return gradle

        saved = run.gradle
        try:
            limit = ("* What went wrong:\nExecution failed for task ':a:test'.\n> Timeout has been exceeded\n\n"
                     "* Try:\n")
            failing = "* What went wrong:\nExecution failed for task ':a:test'.\n> There were failing tests.\n\n* Try:\n"
            for code, results, wanted, said in (
                    (1, ({1}, {1}), "ran", ""), (1, (None, None), "no-tests", ""),
                    (run.STALLED, (None, None), "stalled", limit),
                    # The project's own limit, whether the stopped build left results or none.
                    (1, (None, None), "timed-out", limit), (1, ({1}, {1}), "timed-out", limit),
                    # A test's own timeout is a failing test, and another task's limit is not this run's.
                    (1, ({1}, {1}), "ran", "ATest > a() FAILED\n    test timed out after 5 seconds\n" + failing),
                    (1, ({1}, {1}), "ran", limit.replace(":a:test", ":b:test"))):
                run.gradle = build(code, said)
                block = run.run_in_order(root, {"module": "a"}, ":a:test", ["-Pmine"], "stem", scratch, live, started,
                                         SimpleNamespace(scheme=run.PER_METHOD), {("p.A", "a")}, set(), selected,
                                         lambda since, log: results, 77)
                if block["status"] != wanted or block["seconds"] != 3.5:
                    problems += fail(f"exit {code} with results {results}: {block}")
                if wanted == "ran" and block["first_failure_seconds"] != {"default": 7.0, "ordered": 0.3}:
                    problems += fail(f"the row's two times: {block}")
                if seen["map"] != "at the row's start":
                    problems += fail(f"the ordered run selected from the map {seen['map']!r}")
                left = open(os.path.join(live, "m"), encoding="utf-8").read()
                if seen["handed"]:
                    problems += fail("Gradle was handed the edit's own failures to run first")
                if seen["timeout"] != 77:
                    problems += fail(f"the ordered run may take {seen['timeout']} s, not what is left")
                if left != "after its runs":
                    problems += fail(f"the ordered run left the map {left!r}")
        finally:
            run.gradle = saved
        for needed in (ordered_run.FLAG, "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pmine",
                       sweep_data.TEST_TIMES_ASKED, *run.TIMING_ARM_FLAGS):
            if needed not in seen["arguments"]:
                problems += fail(f"the ordered run is not asked for {needed}")
    return problems


def case_ordered_is_the_shared_arms_alone_and_off_unless_asked():
    problems = 0
    parse = run.argument_parser().parse_args
    demo = "bench/projects/demo.toml"
    if parse([demo]).ordered or run.ordered_refusal(parse([demo])) or run.ordered_refusal(parse([demo, "--ordered"])):
        problems += fail("--ordered is on by itself, or refused on a plain run")
    for other in (["--isolated-capture"], ["--isolated-budget", "2x"], ["--control"], ["--accepted-out", "x"],
                  ["--narrow-line-only"]):
        if not run.ordered_refusal(parse([demo, "--ordered", *other])):
            problems += fail(f"--ordered was taken beside {other[0]}")
    return problems


CASES = (
    case_only_a_narrowed_edit_of_the_shared_arm_that_broke_a_test_is_run,
    case_a_class_s_set_up_is_in_both_times,
    case_a_row_the_run_is_for_says_why_it_was_not_made_and_never_loses_the_row,
    case_the_time_is_from_the_first_test_to_the_first_failure_of_the_edit,
    case_every_failure_only_the_ordered_run_had_is_named,
    case_a_line_without_both_times_is_no_time,
    case_the_plugin_says_whether_it_ordered_the_task,
    case_the_figure_times_only_what_was_ordered_and_names_what_the_order_changed,
    case_no_recall_figure_moves_with_what_the_ordered_run_found,
    case_the_ordered_run_starts_from_the_rows_map_and_leaves_the_one_it_found,
    case_ordered_is_the_shared_arms_alone_and_off_unless_asked,
)


def main():
    problems = 0
    for case in CASES:
        print(case.__name__)
        problems += case()
    print(f"\n{problems} failed check(s)" if problems else f"\n{len(CASES)} cases, all green")
    return 1 if problems else 0


def test_ordered_run():
    assert main() == 0


if __name__ == "__main__":
    sys.exit(main())
