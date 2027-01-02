"""Tests for `sweep_page.py`: the run page shows each merged project's recorded rows, names
what measured nothing and the already-failing tests, and a file it cannot read is a line, not an exit.

Cases return a count of failed checks; one `test_*` entry point asserts.

    python3 bench/test_sweep_page.py
"""

import contextlib
import io
import json
import os
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import sweep_page  # noqa: E402


def fail(message):
    print(f"  FAIL: {message}")
    return 1


def _row(member, outcome="narrowed", status="checked", selected=4, full=10, induced=3,
         already=1, missed=(), **fields):
    row = {"target": f"core/src/main/java/a/Thing.java::body::{member}", "kind": "body",
           "status": status, "decision_outcome": outcome, "selected_distinct": selected,
           "selected_seconds": 12.4, "full_distinct": full, "full_failures": induced,
           "already_failing": already, "full_seconds": 30.6, "missed": list(missed),
           "full_arm_skipped": False, "complement_classes": None, "complement_seconds": None}
    row.update(fields)
    return row


def _project(name, rows, **header):
    return {"project": name, "capture_seconds": 61.2, "baseline_seconds": 40.0,
            "baseline_repeats": 2, "rows_past_target": 1, "preflight": {"seconds": 9.0},
            "mutations": rows, **header}


def _sweep(root, projects, missing=None, folder="", arm="full", raw=None):
    """`merged/` as merge.py writes it, under `folder` for a named shape set; `raw` writes a
    project's file as given text instead of JSON."""
    merged = os.path.join(root, "merged", folder)
    os.makedirs(merged, exist_ok=True)
    for name, data in projects.items():
        with open(os.path.join(merged, f"{name}.json"), "w", encoding="utf-8") as handle:
            handle.write(raw[name] if raw and name in raw else json.dumps(data))
    with open(os.path.join(merged, "sweep.json"), "w", encoding="utf-8") as handle:
        json.dump({"arm": arm, "projects": list(projects), "missing": missing or {}}, handle)
    return os.path.join(root, "merged")


def _cache(root, name, xml=(), methods=None):
    scratch = os.path.join(root, "unpacked", name, "logs", name)
    os.makedirs(scratch)
    with open(os.path.join(scratch, "baseline-cache.json"), "w", encoding="utf-8") as handle:
        json.dump({"key": "k", "repeats": 2, "already_failing": [list(t) for t in xml],
                   "result_keys": "per-method" if methods is not None else "xml",
                   "already_failing_methods": None if methods is None else [list(t) for t in methods]},
                  handle)


def _page(root, merged, run="41"):
    return sweep_page.page(merged, os.path.join(root, "unpacked"), run)


def _section(text, name):
    start = text.index(f"<summary>{name}:")
    return text[start:text.index("</details>", start)]


def _table(section):
    return [line for line in section.splitlines() if line.startswith("| ") and line[2].isdigit()]


def _cells(line):
    return [cell.strip() for cell in line.strip("|").split(" | ")]


def case_each_project_is_a_section_in_sweep_order_holding_its_rows():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        rows = [_row("narrow"), _row("forced", outcome="full-run", selected=10),
                _row("quiet", outcome=None, status="stalled", induced=None, already=None)]
        merged = _sweep(root, {"okio": _project("okio", rows), "demo": _project("demo", rows[:1])})
        text = _page(root, merged)
        if not text.index("<summary>okio:") < text.index("<summary>demo:"):
            problems += fail("the sections are not in sweep.json's order")
        okio = _section(text, "okio")
        table = _table(okio)
        if len(table) != 3:
            problems += fail(f"okio's table holds {len(table)} lines, not 3: {table}")
        first = _cells(table[0])
        if first[:4] != ["1", "`Thing.java::body::narrow`", "narrowed", "4"] or first[5] != "12" \
                or first[6] != "10" or first[8] != "31":
            problems += fail(f"the narrowed row is not its recorded figures: {first}")
        if _cells(table[1])[2] != "full-run" or _cells(table[2])[2] != "stalled":
            problems += fail(f"a row's outcome is not its decision, else its status: {table}")
        if "okio: 3 rows, 1 narrowed, 0 missed" not in okio:
            problems += fail(f"okio's summary line: {okio.splitlines()[0]}")
        if "Record: capture 61 s, baseline 40 s (2 unmodified runs asked for), preflight 9 s, 1 rows past the target." \
                not in okio:
            problems += fail("the record's figures are not above the table")
        if "sweep-results" not in text or "sweep-41" not in text or "## Sweep run 41, full arm" not in text:
            problems += fail("the page does not name the run, its arm and where the results are")
    return problems


def case_why_rows_did_not_narrow_is_counted_per_project_and_cause():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        rows = [_row("narrow", narrowing_cause="narrowed"),
                _row("wide", narrowing_cause="wide:covers"),
                _row("wide2", narrowing_cause="wide:covers"),
                _row("refused", outcome="full-run", narrowing_cause="refused:constant-changed"),
                _row("old")]
        invalid = _row("invalid", status="invalid")
        del invalid["decision_outcome"]
        text = _page(root, _sweep(root, {"demo": _project("demo", rows + [invalid])}))
        table = text[text.index("### Why rows did not narrow"):text.index("### Projects")]
        wanted = ["| demo | `wide:covers` | 2 |", "| demo | `refused:constant-changed` | 1 |",
                  "| demo | `unrecorded` | 1 |"]
        if [line for line in table.splitlines() if line.startswith("| demo")] != wanted:
            problems += fail(f"the cause table: {table}")
    return problems


def case_a_skipped_full_arm_shows_the_complement_marked():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        rows = [_row("complement", full_arm_skipped=True, full_seconds=None, complement_classes=7,
                     complement_seconds=8.2),
                _row("forced", outcome="full-run", full_arm_skipped=True, full_seconds=None)]
        text = _page(root, _sweep(root, {"demo": _project("demo", rows)}))
        table = _table(_section(text, "demo"))
        complement, forced = _cells(table[0]), _cells(table[1])
        if complement[6] != "7 classes †" or complement[8] != "8":
            problems += fail(f"the complement's classes and seconds are not in the full columns: {complement}")
        if forced[6] != "10 †" or forced[8] != "":
            problems += fail(f"a forced row's skipped full arm is not marked: {forced}")
        if sweep_page.SKIPPED_NOTE not in text:
            problems += fail("the mark is not explained")
    return problems


def case_failed_reads_induced_plus_already_and_missed_counts_the_misses():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        rows = [_row("missing", missed=["a.T::x", "a.T::y"])]
        text = _page(root, _sweep(root, {"demo": _project("demo", rows)}))
        cells = _cells(_table(_section(text, "demo"))[0])
        if cells[7] != "3 + 1" or cells[9] != "2":
            problems += fail(f"failed {cells[7]!r}, missed {cells[9]!r}, not '3 + 1' and '2'")
        if "demo: 1 rows, 1 narrowed, 2 missed" not in text:
            problems += fail("the summary line does not count the misses")
    return problems


def case_order_dependent_misses_are_named_beside_the_missed_count_never_taken_from_it():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        rows = [_row("alone", missed=["a.T::x", "a.T::y"], order_dependent=["a.T::x", "a.T::z"]),
                _row("plain", missed=["a.T::y"])]
        merged = _sweep(root, {"demo": _project("demo", rows)})
        without = _page(root, merged)
        path = os.path.join(merged, "sweep.json")
        with open(path, encoding="utf-8") as handle:
            sweep = json.load(handle)
        recall = {"changes": 86, "induced": 1018, "missed": 2, "order_dependent": 2, "other": 0,
                  "undetermined": 2}
        with open(path, "w", encoding="utf-8") as handle:
            json.dump({**sweep, "recall": recall, "unstable": {"demo": ["a.T::y"]}}, handle)
        text = _page(root, merged)
    table = _table(_section(text, "demo"))
    if (_cells(table[0])[9], _cells(table[1])[9]) != ("2 (1 order-dependent)", "1"):
        problems += fail(f"the missed cells: {_cells(table[0])[9]!r}, {_cells(table[1])[9]!r}")
    if "demo: 2 rows, 2 narrowed, 3 missed (1 order-dependent)" not in text:
        problems += fail("the summary line does not split its misses")
    if "Recall: 2 missed (2 order-dependent, 0 other) of 1018 failures induced across 86 changes " \
            "where a miss was possible, fixture projects included; 2 undetermined." not in text:
        problems += fail(f"the recall line: {text.split('### Projects')[0]}")
    if "Unstable: `a.T::y`." not in _section(text, "demo"):
        problems += fail("the project's unstable tests are not named")
    if "Recall:" in without or "Unstable:" in without:
        problems += fail("a sweep without the split has a line for it")
    return problems


def case_tests_a_timed_out_build_did_not_reach_are_counted_apart():
    problems = 0
    row = {**_row("x", induced=4), "missed": ["T::left"], "not_reached": ["T::a", "T::b", "T::c"]}
    with tempfile.TemporaryDirectory() as root:
        merged = _sweep(root, {"demo": _project("demo", [row])})
        path = os.path.join(merged, "sweep.json")
        with open(path, encoding="utf-8") as handle:
            sweep = json.load(handle)
        side = {"rows": 1, "missed": 0, "order_dependent": 0}
        sweep["recall"] = {"missed": 1, "order_dependent": 0, "other": 1, "induced": 1, "changes": 1,
                           "undetermined": 0, "not_reached": 3}
        sweep["isolated"] = {"demo": {"status": "ran", "paired_rows": 1, "slices": 1, "slices_measured": 1,
                                      "shared": side, "isolated": {**side, "not_reached": 3}}}
        with open(path, "w", encoding="utf-8") as handle:
            json.dump(sweep, handle)
        text = _page(root, merged)
    for needed in ("1 rows, 1 narrowed, 1 missed, 3 not reached</summary>", "| 1, 3 not reached |",
                   "0 undetermined, 3 selected but not reached by a build", "| 0 → 0, 3 not reached |"):
        if needed not in text:
            problems += fail(f"the page lacks {needed!r}: {text}")
    if sweep_page.caught(row) != 0:
        problems += fail(f"unreached tests were caught: {sweep_page.caught(row)}")
    return problems


def case_caught_is_induced_less_the_missed_and_the_neither_sets():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        rows = [_row("one", missed=["a.T::x"], ran_but_passed=["a.T::y"]),
                _row("all", undetermined=["a.T::u"], shared_key=["a.T::s"], container_failed=["a.T::c"],
                     nondeterministic=["a.T::n"])]
        cells = [_cells(line) for line in _table(_section(_page(root, _sweep(
            root, {"demo": _project("demo", rows)})), "demo"))]
        if cells[0][4] != "1":
            problems += fail(f"3 induced, 1 missed, 1 ran but passed: caught {cells[0][4]!r}, not 1")
        if cells[1][4] != "0":
            problems += fail(f"3 induced, 4 neither: caught {cells[1][4]!r}, not 0")
        rows = [_row("twice", ran_but_passed=["a.T::f"], fails_unmutated=["a.T::f"])]
        cells = _cells(_table(_section(_page(root, _sweep(root, {"once": _project("once", rows)})),
                                       "once"))[0])
        if cells[4] != "2":
            problems += fail(f"a test in two sets counts once: caught {cells[4]!r}, not 2")
    return problems


def case_a_row_missing_fields_is_empty_cells_and_the_page_still_exits_0():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        old = {"target": "A.java::body::x", "status": "checked", "selected_distinct": 3}
        merged = _sweep(root, {"demo": _project("demo", [old])})
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = sweep_page.main([merged, os.path.join(root, "unpacked")])
        cells = _cells(_table(_section(out.getvalue(), "demo"))[0])
        if code != 0 or cells[3] != "3" or any(cells[i] for i in (4, 5, 6, 7, 8, 9)):
            problems += fail(f"exit {code}; an older row's absent fields are not empty cells: {cells}")
    return problems


def case_a_row_without_arms_names_its_status():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        rows = [{"target": "A.java::body::x", "status": "build-failed"},
                {"target": "B.java::body::y", "status": "rejected"}]
        table = _table(_section(_page(root, _sweep(root, {"demo": _project("demo", rows)})), "demo"))
        for line, status in zip(table, ("build-failed", "rejected")):
            cells = _cells(line)
            if cells[2] != status or any(cells[3:]):
                problems += fail(f"a {status} row: {cells}")
    return problems


def case_an_older_sweep_file_names_its_missing_projects_as_not_measured():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        merged = _sweep(root, {"demo": _project("demo", [_row("x")])},
                        missing={"kafka": "its record job failed"})
        text = _page(root, merged)
        if "### Not measured (1)\n\n- **kafka**: its record job failed" not in text \
                or text.index("kafka") > text.index("<summary>demo:"):
            problems += fail("the missing project is not named with its reason before the sections")
    return problems


def case_each_arm_that_measured_nothing_is_a_line_with_its_cause_and_skips_by_design_are_not():
    entry = lambda project, arm, slice_, status, cause, detail: {  # noqa: E731
        "project": project, "arm": arm, "slice": slice_, "status": status, "cause": cause,
        "cause_detail": detail}
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        merged = _sweep(root, {"demo": _project("demo", [_row("x")])},
                        missing={"ktlint": "its record job failed"})
        path = os.path.join(merged, "sweep.json")
        with open(path, encoding="utf-8") as handle:
            sweep = json.load(handle)
        sweep["not_measured"] = [
            entry("demo", "isolated", "2/3", "not-measured", "out-of-time", None),
            entry("demo-maven", "budget", None, "by-design", "maven", "a Maven project"),
            entry("ktlint", "budget", None, "not-measured", "record-failed", "Central said 429")]
        sweep["budget"] = {"demo": {"status": "did-not-finish",
                                    "reason": "the budget recording left no map"}}
        with open(path, "w", encoding="utf-8") as handle:
            json.dump(sweep, handle)
        text = _page(root, merged)
        wanted = ("### Not measured (2)\n\n- **demo** isolated 2/3: `out-of-time`\n"
                  "- **ktlint** budget: `record-failed`: Central said 429\n")
        if wanted not in text or "demo-maven" in text or "its record job failed" in text:
            problems += fail(f"the not-measured section: {text.split('Results:')[0]}")
        if "- **demo**: budget arm did-not-finish: the budget recording left no map" not in text:
            problems += fail(f"the budget arm's state: {text.split('### Projects')[0]}")
        sweep["not_measured"][2].update(status="expected", cause="out-of-time", expected_because="too long")
        sweep["budget_recorded"] = ["okio"]
        with open(path, "w", encoding="utf-8") as handle:
            json.dump(sweep, handle)
        text = _page(root, merged)
        for needed in ("- **ktlint** budget: `out-of-time`: Central said 429; expected: too long\n",
                       "**okio** has a budget recording: remove `budget_recording_may_lack` from "
                       "`bench/projects/okio.toml`."):
            if needed not in text:
                problems += fail(f"the page lacks {needed!r}: {text.split('Results:')[0]}")
        sweep["not_measured"] = [sweep["not_measured"][1]]
        with open(path, "w", encoding="utf-8") as handle:
            json.dump(sweep, handle)
        if "Not measured" in _page(root, merged):
            problems += fail("a sweep that skipped by design only has a not-measured section")
    return problems


def case_a_clean_build_yoriwake_breaks_is_named_first_with_its_cause():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        merged = _sweep(root, {"demo": _project("demo", [_row("x")])})
        path = os.path.join(merged, "sweep.json")
        with open(path, encoding="utf-8") as handle:
            sweep = json.load(handle)
        if "Clean first builds" in _page(root, merged):
            problems += fail("a sweep from before the first builds were recorded shows them")
        odd = lambda status, cause: {"status": status, "phase": "before-tests",  # noqa: E731
                                     "cause": cause, "seconds": {"with": 30.0, "without": 60.0}}
        sweep["first_builds"] = {"demo": {"status": "ok", "seconds": {"with": 90.0}},
                                 "kafka": odd("fails-without-yoriwake", "no such task"),
                                 "okio": odd("fails-only-with-yoriwake", "no jar")}
        with open(path, "w", encoding="utf-8") as handle:
            json.dump(sweep, handle)
        wanted = ("### Clean first builds with yoriwake (3): 1 fails only with yoriwake\n\n"
                  "- **okio**: `fails-only-with-yoriwake`, before-tests: no jar\n"
                  "- **kafka**: `fails-without-yoriwake`, before-tests: no such task\n\n"
                  "1 of 3 passed; 4.5 runner minutes.\n")
        text = _page(root, merged)
        if wanted not in text:
            problems += fail(f"the first builds: {text.split('Results:')[0]}")
        sweep["first_builds"]["spring"] = {**odd("known-failures-with-yoriwake", "There were failing tests"),
                                           "phase": "tests", "known_because": {"p.A": "JaCoCo's agent", "p.B": "too"}}
        with open(path, "w", encoding="utf-8") as handle:
            json.dump(sweep, handle)
        text = _page(root, merged)
        for needed in ("(4): 1 fails only with yoriwake", "- **spring**: `known-failures-with-yoriwake`, `p.A`: "
                       "JaCoCo's agent\n- **spring**: `known-failures-with-yoriwake`, `p.B`: too\n\n1 of 4 passed"):
            if needed not in text:
                problems += fail(f"the page lacks {needed!r}: {text.split('Results:')[0]}")
        sweep["first_builds"] = {"demo": 3}
        with open(path, "w", encoding="utf-8") as handle:
            json.dump(sweep, handle)
        if "could not be shown" not in _page(root, merged) or "<summary>demo:" not in _page(root, merged):
            problems += fail("an odd entry costs the page its rows")
    return problems


def case_the_budget_arm_counts_the_projects_whose_pick_was_empty_by_design():
    """A budget that picked no class is the shared map: not a failure, one counted line."""
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        merged = _sweep(root, {"demo": _project("demo", [_row("x")]),
                               "okio": _project("okio", [_row("x")])})
        path = os.path.join(merged, "sweep.json")
        with open(path, encoding="utf-8") as handle:
            sweep = json.load(handle)
        sweep["not_measured"] = [
            {"project": name, "arm": "budget", "slice": None, "status": "by-design",
             "cause": "empty-pick", "cause_detail": "picked no test class"} for name in ("demo", "okio")]
        sweep["budget"] = {name: {"status": "did-not-finish",
                                  "reason": "0 of 1 slices measured their budget arm"}
                           for name in ("demo", "okio")}
        with open(path, "w", encoding="utf-8") as handle:
            json.dump(sweep, handle)
        text = _page(root, merged)
        if ("- 2 project(s) picked no test class within the budget, so their map is the shared one "
                "and they are left out: demo, okio") not in text or "did-not-finish" in text \
                or "Not measured" in text:
            problems += fail(f"the budget arm's empty picks: {text.split('### Projects')[0]}")
    return problems


def case_the_fail_fast_order_has_a_section_only_where_it_was_run():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        merged = _sweep(root, {"demo": _project("demo", [_row("x")])})
        if "Fail-fast order" in _page(root, merged):
            problems += fail("a sweep without ordered runs has their section")
        path = os.path.join(merged, "sweep.json")
        with open(path, encoding="utf-8") as handle:
            sweep = json.load(handle)
        sweep["ordered"] = {
            "rows": 9, "timed_rows": 6, "timed_projects": 2, "default_seconds_median": 8.4,
            "ordered_seconds_median": 0.25, "ratio_median": 0.03, "sooner": 5, "later": 1,
            "orders": {"fail-fast": 6, "off: no Jupiter": 1}, "not_run": {"a Maven project": 2},
            "not_shown": {"okio": [["T::body::x", [f"p.A::t{n}" for n in range(7)]]]}, "shown_only_ordered": {},
            "ran_other_tests": {"okio": ["T::body::y"]}}
        for figure, wanted in (
                (sweep["ordered"], ("### Fail-fast order (6 of 9 edits timed, 2 projects)", "median 8.40 s in the suite's order, 0.25 s",
                                    "median ratio 0.03; sooner on 5, later on 1", "- not ordered, off: no Jupiter: 1",
                                    "- not run, a Maven project: 2", "failed in the suite's order only", "and 2 more",
                                    "the two runs held other tests on 1 edit(s)")),
                ({**sweep["ordered"], "timed_rows": 0, "timed_projects": 0, "default_seconds_median": None,
                  "ordered_seconds_median": None, "ratio_median": None}, ("median n/a in the suite's order",)),
                ({**sweep["ordered"], "timed_out": {"mockk": 8, "okio": 1}, "failed_only_ordered": {
                    "okio": [["T::body::z", [f"p.O::t{n}" for n in range(7)]]]}},
                 ("- ended at the project's own time limit, so compared with nothing: 9 (mockk 8, okio 1)",
                  "flaky: " + ", ".join(f"`p.O::t{n}`" for n in range(7)) + "\n")),
                ({"rows": 1}, ("The fail-fast order's figure could not be shown", "### Projects (1)"))):
            with open(path, "w", encoding="utf-8") as handle:
                json.dump({**sweep, "ordered": figure}, handle)
            text = _page(root, merged)
            for needed in wanted:
                if needed not in text:
                    problems += fail(f"the page lacks {needed!r}: {text.split('### Projects')[0]}")
            # A sweep from before these two fields says nothing of either.
            if "timed_out" not in figure and ("own time limit" in text or "not by the edit" in text):
                problems += fail(f"an older sweep's page: {text.split('### Projects')[0]}")
    return problems


def case_the_already_failing_tests_are_each_named_once_after_the_table():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        merged = _sweep(root, {"demo": _project("demo", [_row("x")]),
                               "okio": _project("okio", [_row("x")])})
        _cache(root, "demo", xml=[("a.T", "x")],
               methods=[("a.T", "x > [1]"), ("a.T", "x > [2]"), ("b.U", "y")])
        _cache(root, "okio", xml=[("c.V", "z")])
        text = _page(root, merged)
        demo = _section(text, "demo")
        named = [line for line in demo.splitlines() if line.startswith("- `")]
        if named != ["- `a.T::x > [1]`", "- `a.T::x > [2]`", "- `b.U::y`"] \
                or demo.index("(3):") < demo.index("| 1 |"):
            problems += fail(f"demo's per-method set is not named once after the table: {named}")
        if "- `c.V::z`" not in _section(text, "okio"):
            problems += fail("a cache of XML keys alone is not named")
    return problems


def case_no_baseline_cache_says_where_the_set_came_from():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        merged = _sweep(root, {"demo": _project("demo", [_row("x")]),
                               "iso": _project("iso", [_row("x")], paired_with="results/iso.json")})
        text = _page(root, merged)
        if "no baseline cache" not in _section(text, "demo"):
            problems += fail("a project without a cache does not say so")
        if "from the paired file `results/iso.json`" not in _section(text, "iso"):
            problems += fail("a paired arm does not name its paired file")
    return problems


def case_a_project_file_that_is_not_json_is_a_line_and_the_rest_are_written():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        merged = _sweep(root, {"broken": {}, "demo": _project("demo", [_row("x")])},
                        raw={"broken": "{not json"})
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = sweep_page.main([merged, os.path.join(root, "unpacked")])
        text = out.getvalue()
        if code != 0 or "- **broken**: `broken.json` could not be read" not in text \
                or "<summary>demo:" not in text:
            problems += fail(f"exit {code}; an unreadable file is not a line beside the others: {text}")
    return problems


def case_an_unreadable_sweep_file_or_an_odd_row_is_a_line_and_exits_0():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        merged = os.path.join(root, "merged")
        os.makedirs(merged)
        for text in ("{not json", "[]"):
            with open(os.path.join(merged, "sweep.json"), "w", encoding="utf-8") as handle:
                handle.write(text)
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                code = sweep_page.main([merged, os.path.join(root, "unpacked")])
            if code != 0 or "could not be read" not in out.getvalue():
                problems += fail(f"sweep.json {text!r}: exit {code}, {out.getvalue()!r}")
    with tempfile.TemporaryDirectory() as root:
        odd = _row("odd", ran_but_passed=5)
        merged = _sweep(root, {"odd": _project("odd", [odd]), "demo": _project("demo", [_row("x")])})
        text = _page(root, merged)
        if "<summary>demo:" not in text or "**odd**: `odd.json` could not be shown" not in text:
            problems += fail(f"a row the page cannot show cost the other projects their sections: {text}")
    return problems


def case_a_shape_set_folder_is_read_as_the_default_set_is():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        merged = _sweep(root, {"demo": _project("demo", [_row("x")])}, folder="pool-v1")
        if len(_table(_section(_page(root, merged), "demo"))) != 1:
            problems += fail("the shape set's sweep.json and project file were not read")
    return problems


def case_no_sweep_file_is_said_and_exits_0():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = sweep_page.main([os.path.join(root, "merged"), os.path.join(root, "unpacked")])
        if code != 0 or "nothing was merged" not in out.getvalue():
            problems += fail(f"exit {code}: {out.getvalue()!r}")
    return problems


def case_a_target_with_a_pipe_stays_in_its_cell():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        rows = [_row("x", target="src/A.kt::constant::a|b")]
        line = _table(_section(_page(root, _sweep(root, {"demo": _project("demo", rows)})), "demo"))[0]
        if "`A.kt::constant::a\\|b`" not in line:
            problems += fail(f"a pipe in a target is not escaped: {line}")
    return problems


def case_a_test_that_fails_with_yoriwake_alone_is_named():
    """Flaky, or broken by the plugin: no other line of the page would say so."""
    failures = 0
    removed = {"T::both": ["recording", "baseline"], "T::once": ["repeat-4"],
               "T::ours": ["first-build", "recording"], "T::old": [2]}
    with tempfile.TemporaryDirectory() as root:
        merged = _sweep(root, {"demo": _project("demo", [_row("a")], baseline_removed=removed),
                               "okio": _project("okio", [_row("a")], baseline_removed=None)})
        page = _page(root, merged)
    said = "**Failed on the unmodified tree with yoriwake and in no run without it (1):** `T::ours` " \
           "(first-build, recording)."
    if said not in _section(page, "demo"):
        failures += fail(f"the test is not named: {_section(page, 'demo')}")
    if "Failed on the unmodified tree with yoriwake" in _section(page, "okio"):
        failures += fail("a project where no test failed has the line")
    return failures


def case_a_paired_isolated_arm_is_shown_beside_the_shared_one_or_its_reason_is():
    arm = lambda narrowed, tests, seconds, recording: {  # noqa: E731
        "rows": 3, "narrowed": narrowed, "tests_run": tests, "selected_seconds": seconds,
        "recording_seconds": recording}
    states = {"demo": {"status": "ran", "paired_rows": 3, "asked_rows": 1,
                       "shared": {**arm(1, 24, 37.2, 61.2), "missed": 1, "order_dependent": 0,
                                  "share_median": 0.9964},
                       "isolated": {**arm(3, 9, None, 140.0), "missed": 2,
                                    "order_dependent": 2}},
              "part": {"status": "ran", "paired_rows": 2, "slices_measured": 1, "slices": 2,
                       "shared": arm(1, 8, 4.0, 61.2), "isolated": arm(2, 2, 3.0, 140.0)},
              "okio": {"status": "did-not-finish", "reason": "1 of 2 slices measured their "
                                                             "isolated arm"},
              "demo-maven": {"status": "not run", "reason": "a Maven project, which has no "
                                                            "isolated capture"}}
    failures = 0
    with tempfile.TemporaryDirectory() as root:
        merged = _sweep(root, {name: _project(name, [_row("a")]) for name in states})
        without = _page(root, merged)
        path = os.path.join(merged, "sweep.json")
        with open(path, encoding="utf-8") as handle:
            sweep = json.load(handle)
        for isolated in (states, {"demo": "odd", "okio": None}):
            with open(path, "w", encoding="utf-8") as handle:
                json.dump({**sweep, "isolated": isolated}, handle)
            text = _page(root, merged)
            if isolated is states:
                shown = text
            elif "<summary>demo:" not in text:
                failures += fail("an odd isolated entry cost the page its projects")
    if "Isolated capture" in without:
        failures += fail("a run without the arm has a section for it")
    if "| demo | 3, 1 asked | 1 → 3 | 99.6% →  | 24 → 9 | 37 →  | 61 → 140 | 1 → 2 (2 order-dependent) |" \
            not in shown:
        failures += fail(f"both arms of demo: {shown.split('### Projects')[0]}")
    if "| part | 2 (1 of 2 slices) | 1 → 2 |" not in shown:
        failures += fail(f"a partly measured arm: {shown.split('### Projects')[0]}")
    for line in ("- **okio**: isolated arm did-not-finish: 1 of 2 slices",
                 "- **demo-maven**: isolated arm not run: a Maven project",
                 "(2 of 4 projects)"):
        if line not in shown:
            failures += fail(f"the page lacks {line!r}")
    if shown.index("Isolated capture") > shown.index("### Projects"):
        failures += fail("the arms are compared after the projects' rows")
    return failures


def _replay_file(root, **over):
    """A merged real-commit figure, as `commit_replay.py --merge` writes it."""
    alpha = {"drawn": 8, "replayed": 6, "narrowed": 2, "selected_fewer": 1, "forced": 3,
             "unrecorded": 1, "causes": {"full-run:unmappable-paths": 2, "refusal:schema": 1},
             "not_asked": {"does-not-apply": 2}, "sums": True}
    beta = {"drawn": 8, "replayed": 2, "narrowed": 1, "selected_fewer": 1, "forced": 1,
            "unrecorded": 0, "causes": {"full-run:unmappable-paths": 1},
            "not_asked": {"budget": 6}, "sums": True}
    figure = {"drawn": 16, "replayed": 8, "narrowed": 3, "selected_fewer": 2, "forced": 4,
              "unrecorded": 1, "causes": {"full-run:unmappable-paths": 3, "refusal:schema": 1},
              "not_asked": {"budget": 6, "does-not-apply": 2}, "sums": True}
    merged = {"schema": "commit-replay/v1", "window": "the newest commits", "commits": ["8"],
              "plugin_commits": ["abc123"], "figure": figure,
              "projects": {"alpha": {"distribution": alpha, "tree_restored": True},
                           "beta": {"distribution": beta, "tree_restored": True}},
              "missing": ["gamma"], "not_replayed": {"demo": "no upstream history"},
              "cut_short": ["beta"], "caveats": ["A share of commits, not of seconds."]}
    merged.update(over)
    path = os.path.join(root, "commit-replay.json")
    with open(path, "w", encoding="utf-8") as handle:
        json.dump(merged, handle)
    return path


def case_the_real_commit_share_is_over_the_replayed_never_the_drawn():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        text = sweep_page.replay_section(_replay_file(root))
        if "**3 of 8 real commits narrowed (37.5%)**" not in text:
            problems += fail(f"the figure's line reads {text.splitlines()[2]!r}")
        if "16 commits were drawn and 8 not asked" not in text:
            problems += fail("the drawn and the not asked are not counted apart")
        for line in ("| `full-run:unmappable-paths` | 3 | 37.5% |", "| `no kind recorded` | 1 | 12.5% |",
                     "| `budget` | 6 | 37.5% |", "| alpha | 8 | 6 | 2 | 3 | 1 | 2 | "
                     "`full-run:unmappable-paths` |"):
            if line not in text:
                problems += fail(f"the page lacks {line!r}")
        if "- A share of commits, not of seconds." not in text:
            problems += fail("the page does not say what the figure may claim")
    return problems


def case_the_paired_ask_is_a_block_of_its_own_and_absent_without_one():
    problems = 0
    block = {"projects": 2, "replayed": 4, "narrowed": 3, "per_jar": 2, "shares": [0.1, 0.2, 0.5],
             "median_share": 0.2, "forced": 1, "unrecorded": 0, "asked": 4,
             "causes": {"refusal:dependency-added": 1}, "not_asked": {}, "sums": True}
    with tempfile.TemporaryDirectory() as root:
        text = sweep_page.replay_section(_replay_file(root, narrow_dependencies=block))
        for line in ("### Version-only commits with `-Pyoriwake.narrowDependencies`",
                     "**3 narrowed (75.0% of those asked)**, 2 of them forced without it, so by "
                     "the per-jar rule; median share of the tests 20.0%.",
                     "| `refusal:dependency-added` | 1 | 25.0% |",
                     "**3 of 8 real commits narrowed (37.5%)**"):
            if line not in text:
                problems += fail(f"the page lacks {line!r}")
        if "narrowDependencies" in sweep_page.replay_section(_replay_file(root)):
            problems += fail("a merge with no paired ask shows its block")
    return problems


def case_a_project_with_no_replay_file_is_named_not_counted_as_zero():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        text = sweep_page.replay_section(_replay_file(root))
        for line in ("No file from its record job (1): gamma.",
                     "Stopped by the time budget (1): beta.",
                     "Not replayed (1): demo (no upstream history)."):
            if line not in text:
                problems += fail(f"the page lacks {line!r}")
        if "| gamma |" in text or "| demo |" in text:
            problems += fail("a project that was not replayed has a row of counts")
        if "Tree not put back" in text:
            problems += fail("a tree that was put back is named as one that was not")
        with open(_replay_file(root), encoding="utf-8") as handle:
            dirty = json.load(handle)["projects"]
        dirty["alpha"]["tree_restored"] = False
        text = sweep_page.replay_section(_replay_file(root, projects=dirty))
        if "Tree not put back to the pin (1): alpha." not in text:
            problems += fail("a checkout left off its pin is not named")
        figure = {"drawn": 1, "replayed": 0, "narrowed": 0, "selected_fewer": 0, "forced": 0,
                  "unrecorded": 0, "causes": {}, "not_asked": {"budget": 1}, "sums": False}
        text = sweep_page.replay_section(_replay_file(root, figure=figure))
        if "(n/a)" not in text or "DO NOT ADD UP" not in text:
            problems += fail("no commit replayed, or counts that do not add up, are not said")
    return problems


def case_a_run_that_only_replayed_commits_has_that_section_alone():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        def printed(*extra):
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                code = sweep_page.main([os.path.join(root, "merged"),
                                        os.path.join(root, "unpacked"), *extra])
            return code, out.getvalue()

        path = _replay_file(root)
        code, text = printed("--commit-replay", path)
        if code != 0 or "real commits narrowed" not in text or "nothing was merged" in text:
            problems += fail(f"exit {code}: {text!r}")
        code, text = printed("--commit-replay", os.path.join(root, "absent.json"))
        if code != 0 or "nothing was merged" not in text:
            problems += fail("an absent figure changed the page of a run with no rows")
        _sweep(root, {"demo": _project("demo", [_row("x")])})
        code, text = printed("--commit-replay", path)
        if code != 0 or not text.index("## Real commits replayed") < text.index("<summary>demo:"):
            problems += fail("a run with rows and a figure does not show both, the figure first")
        with open(path, "w", encoding="utf-8") as handle:
            handle.write("{")
        code, text = printed("--commit-replay", path)
        if code != 0 or "could not be read" not in text:
            problems += fail(f"an unreadable figure: exit {code}")
    return problems


def case_the_doctor_s_disagreements_are_said_in_full_and_every_project_has_a_line():
    problems = 0
    agree, other = {"verdict": "agree", "why": "x"}, {"verdict": "not-compared", "why": "a|b"}
    differs = {"verdict": "disagree", "why": "the doctor lists no native library"}
    merged = {"projects": {
        "alpha": {"status": "ran", "seconds": 60.0, "disagreements": ["natives"],
                  "notes": ["jna#.tmp was loaded"], "checks": {"framework": agree, "natives": differs}},
        "beta": {"status": "ran", "seconds": 30.0, "disagreements": [], "notes": [],
                 "checks": {"framework": other, "natives": agree}},
        "delta": {"status": "failed", "cause": "exit 1: x", "seconds": 6.0, "disagreements": [],
                  "notes": [], "checks": {}}},
        "missing": ["gamma"], "checked": 2, "disagreeing": ["alpha"], "seconds": 96.0,
        "budget_runner_hours": 0.5, "verdicts": {"framework": {}, "natives": {}}}
    with tempfile.TemporaryDirectory() as root:
        path = os.path.join(root, "doctor-check.json")
        with open(path, "w", encoding="utf-8") as handle:
            json.dump(merged, handle)
        text = sweep_page.doctor_section(path)
        for needed in ("on 2 of 4 projects: **1 disagree**", "took 1.6 runner minutes, of a budget of 30",
                       "- **alpha**, natives: the doctor lists no native library", "- **alpha**: jna#.tmp was loaded",
                       "| alpha | agree | **disagree** | 60 |", "| beta | not compared: a\\|b | agree | 30 |",
                       "| delta | failed: exit 1: x |  | 6 |", "record job (1): gamma"):
            if needed not in text:
                problems += fail(f"the doctor's section lacks {needed!r}: {text}")
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = sweep_page.main([root, root, "--doctor-check", path])
            sweep_page.main([root, root, "--doctor-check", path + ".absent"])
        if code != 0 or out.getvalue().count("## Doctor against the recordings") != 1:
            problems += fail("the page does not show the section exactly where its file exists")
        with open(path, "w", encoding="utf-8") as handle:
            handle.write("{}")
        if "could not be read" not in sweep_page.doctor_section(path):
            problems += fail("an unreadable file is not said")
    return problems


CASES = (
    case_the_doctor_s_disagreements_are_said_in_full_and_every_project_has_a_line,
    case_the_real_commit_share_is_over_the_replayed_never_the_drawn,
    case_a_project_with_no_replay_file_is_named_not_counted_as_zero,
    case_a_run_that_only_replayed_commits_has_that_section_alone,
    case_each_project_is_a_section_in_sweep_order_holding_its_rows,
    case_a_skipped_full_arm_shows_the_complement_marked,
    case_failed_reads_induced_plus_already_and_missed_counts_the_misses,
    case_order_dependent_misses_are_named_beside_the_missed_count_never_taken_from_it,
    case_caught_is_induced_less_the_missed_and_the_neither_sets,
    case_a_row_missing_fields_is_empty_cells_and_the_page_still_exits_0,
    case_a_row_without_arms_names_its_status,
    case_an_older_sweep_file_names_its_missing_projects_as_not_measured,
    case_each_arm_that_measured_nothing_is_a_line_with_its_cause_and_skips_by_design_are_not,
    case_the_budget_arm_counts_the_projects_whose_pick_was_empty_by_design,
    case_the_already_failing_tests_are_each_named_once_after_the_table,
    case_no_baseline_cache_says_where_the_set_came_from,
    case_a_project_file_that_is_not_json_is_a_line_and_the_rest_are_written,
    case_an_unreadable_sweep_file_or_an_odd_row_is_a_line_and_exits_0,
    case_a_shape_set_folder_is_read_as_the_default_set_is,
    case_no_sweep_file_is_said_and_exits_0,
    case_a_target_with_a_pipe_stays_in_its_cell,
    case_the_fail_fast_order_has_a_section_only_where_it_was_run,
    case_a_paired_isolated_arm_is_shown_beside_the_shared_one_or_its_reason_is,
    case_why_rows_did_not_narrow_is_counted_per_project_and_cause,
)


def main():
    problems = 0
    for case in CASES:
        print(case.__name__)
        problems += case()
    if problems:
        print(f"\n{problems} failed check(s)")
        return 1
    print(f"\n{len(CASES)} cases, all green")
    return 0


def test_sweep_page():
    assert main() == 0


if __name__ == "__main__":
    sys.exit(main())
