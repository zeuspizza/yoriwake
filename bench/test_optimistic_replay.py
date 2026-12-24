"""Tests for `optimistic_replay.py`: which failures a loosened set puts at risk and misses, how a
failure joins to the record, the bar's per-project minimums, the self-check, which results files it
reads, and what it makes of the agent's answer. The agent here is a stub; the real one answers in
`test_replay_decisions.py`, which has its jar.

Cases return a count of failed checks; one `test_*` entry point asserts.

    python3 bench/test_optimistic_replay.py
"""

import json
import os
import sys
import tempfile
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import optimistic_replay as opt  # noqa: E402
import run  # noqa: E402


def fail(message):
    print(f"  FAIL: {message}")
    return 1


def _id(klass, method):
    return f"[engine:junit-jupiter]/[class:{klass}]/[method:{method}()]"


A, B, C, D = (_id("p.T", m) for m in ("a", "b", "c", "d"))


def _row(induced, rules):
    included = [t for t, tokens in rules.items() if tokens != ("none",)]
    return {"induced": induced, "decision_rows": len(rules), "decision_included": len(included)}


def case_a_failure_only_a_loosened_window_selected_is_missed_and_one_with_coverage_is_not():
    failures = 0
    rules = {A: ("shares-jvm-changed-class",), B: ("reaches-change", "shares-jvm-changed-class"),
             C: ("reaches-change",), D: ("none",)}
    result = opt.evaluate_row(_row(["p.T::a", "p.T::b", "p.T::c"], rules), rules, opt.PAIR)
    if result["at_risk"] != 2:
        failures += fail(f"a and b carry a window, c does not: at risk {result['at_risk']}")
    if result["missed_tests"] != ["p.T::a"]:
        failures += fail(f"only a loses every rule: {result['missed_tests']}")
    if result["optimistic_included"] != 2 or abs(result["gain"] - 0.25) > 1e-9:
        failures += fail(f"b and c stay, one of four rows saved: {result}")
    return failures


def case_a_failure_no_decided_test_names_is_at_risk_and_missed():
    failures = 0
    rules = {C: ("reaches-change",)}
    result = opt.evaluate_row(_row(["q.Other::x"], rules), rules, opt.PAIR)
    if (result["at_risk"], result["missed"]) != (1, 1):
        failures += fail(f"an unreadable failure must not clear a miss: {result}")
    return failures


def case_class_rounding_keeps_a_sibling_only_while_its_class_has_a_test_that_stays():
    failures = 0
    rules = {A: ("reaches-change",), B: ("class-granularity", "shares-jvm-changed-class"),
             _id("p.U", "e"): ("class-granularity", "shares-jvm-changed-class"),
             _id("p.U", "f"): ("shares-jvm-changed-class",)}
    stays = opt.kept(rules, opt.PAIR)
    if B not in stays:
        failures += fail("b runs with a, which stays")
    if _id("p.U", "e") in stays:
        failures += fail("no test of p.U stays, so its rounding brings nothing back")
    for segment in ("nested-class:N", "fq-nested-class:p.Base$N"):
        nested = "[engine:junit-jupiter]/[class:p.V]/[" + segment + "]/[method:n()]"
        if nested not in opt.kept({_id("p.V", "own"): ("reaches-change",), nested: ("class-granularity",)}, opt.PAIR):
            failures += fail(f"rounding keeps the outermost class whole, with its {segment}")
    if opt.kept(rules, opt.PAIR, rounding=False) != {A}:
        failures += fail("without rounding only a stays")
    return failures


def case_a_class_that_runs_whole_stays_with_no_sibling_selected_and_under_any_loosened_set():
    failures = 0
    whole = {_id("p.W", m): ("class-runs-whole",) for m in ("a", "b")}
    whole[_id("p.W", "c")] = ("class-runs-whole", "shares-jvm-changed-class")
    rules = {**whole, D: ("none",)}
    if opt.kept(rules, frozenset()) != set(whole):
        failures += fail(f"p.W runs whole with nothing else selected: {opt.kept(rules, frozenset())}")
    if opt.kept(rules, opt.PAIR) != set(whole):
        failures += fail(f"the pair loosened does not reach a class that runs whole: "
                         f"{opt.kept(rules, opt.PAIR)}")
    if opt.kept(rules, opt.PAIR, rounding=False) != set():
        failures += fail("without rounding nothing of p.W stays")
    return failures


def case_a_test_another_depends_on_stays_but_brings_no_sibling_and_is_no_coverage_rule():
    failures = 0
    rules = {A: ("depended-on",), B: ("class-granularity", "shares-jvm-changed-class")}
    for loosened in (frozenset(), opt.PAIR):
        if opt.kept(rules, loosened) != {A}:
            failures += fail(f"only the test depended on stays under {loosened}: {opt.kept(rules, loosened)}")
    if opt.kept(rules, opt.PAIR, rounding=False) != set() or opt.run.coverage_only(("depended-on",)):
        failures += fail("a dependency is not a rule coverage alone applies")
    return failures


def case_an_xml_key_of_a_nested_class_joins_every_class_that_may_have_run_it():
    """`p.Sub` inherits `p.Base$N`; an XML key names `p.Base$N` for both, and the older id of
    `Sub`'s run does not say so. Dropping `Sub`'s only rule may lose the failure."""
    failures = 0
    base, sub = (f"[engine:junit-jupiter]/[class:p.{c}]/[nested-class:N]/[method:i()]" for c in ("Base", "Sub"))
    rules = {base: ("reaches-change",), sub: ("shares-jvm-changed-class",)}
    row = _row(["p.Base$N::i"], rules)
    if opt.evaluate_row(row, rules, opt.PAIR)["missed"] != 1:
        failures += fail("an XML key was read as its declaring class's own run")
    named = {**row, "failure_names": "per-method"}
    if opt.evaluate_row(named, rules, opt.PAIR)["missed"]:
        failures += fail("a key without a runner, on a row that names them, is its own class's")
    named["induced"] = ["p.Base$N::class p.Sub$N > i"]
    if opt.evaluate_row(named, rules, opt.PAIR)["missed"] != 1:
        failures += fail("a key naming its runner did not join the runner's test")
    return failures


def case_failures_join_through_escapes_nested_classes_templates_and_display_names():
    failures = 0
    vintage = ("[engine:junit-vintage]/[runner:p.R]/[test:%5BV%5D]/"
               "[test:next%5BV%5D(p.R)]")
    nested = "[engine:junit-jupiter]/[class:p.O]/[nested-class:N]/[method:m()]"
    inherited = "[engine:junit-jupiter]/[class:p.O]/[fq-nested-class:p.Base$N]/[method:i()]"
    deeper = inherited.replace("/[method:i()]", "/[nested-class:D]/[method:j()]")
    template = "[engine:junit-jupiter]/[class:p.K]/[test-template:t(p.K$Args)]"
    spock = "[engine:spock]/[spec:p.S]/[feature:$spock_feature_0_0]"
    joiner = opt.Joiner({vintage: (), nested: (), inherited: (), deeper: (), template: (), spock: ()})
    expected = {"p.R::next[V]": ("exact", [vintage]), "p.R::[V] > next[V]": ("method", [vintage]),
                "p.O$N::m": ("exact", [nested]),
                "p.Base$N::i": ("exact", [inherited]), "p.Base$N$D::j": ("exact", [deeper]),
                "p.Base$N::class p.O$N > i": ("exact", [inherited]),
                "p.Declaring$N::class p.O$N > m": ("exact", [nested]),
                'p.K::"t(Args).args=x"': ("method", [template]),
                "p.S::reads [a: 1, #0]": ("class", [spock]),
                "p.Z::m": (None, [])}
    for failure, want in expected.items():
        got = joiner.join(failure)
        if got != want:
            failures += fail(f"{failure}: {got}, expected {want}")
    return failures


def case_a_project_under_ten_at_risk_does_not_count_toward_the_ten_project_minimum():
    failures = 0
    projects = {f"p{i}": (10, 0) for i in range(8)}
    projects["small"] = (9, 0)
    projects["big"] = (200, 1)
    verdict = opt.judge(projects, [0.5])
    if verdict["checks"]["projects_with_10_at_least_10"]:
        failures += fail("nine projects of ten or more and one of nine is short of ten")
    projects["small"] = (10, 0)
    verdict = opt.judge(projects, [0.5])
    if not verdict["qualifies"]:
        failures += fail(f"ten projects of ten or more, 1 miss in 290: {verdict['checks']}")
    if opt.judge(projects, [0.05, 0.0, 0.5])["checks"]["gain_at_least_10pp"]:
        failures += fail("a median gain of 5 pp is below the 10 pp bar")
    over = {**projects, "x": (10, 1), "y": (10, 1), "z": (10, 1), "w": (10, 1)}
    if opt.judge(over, [0.5])["checks"]["at_most_3_projects_over_5pct"]:
        failures += fail("four projects over 5%")
    return failures


def case_the_self_check_fails_on_an_altered_coverage_only_digest():
    failures = 0
    rules = {A: ("reaches-change",), B: ("shares-jvm-unobserved",), C: ("none",)}
    decisions = {"rules": rules, "included": [A, B]}
    row = {"coverage_only_included": 1, "coverage_only_digest": run.selected_digest([A])}
    if opt.self_check(row, decisions) is not None:
        failures += fail(f"a matching row: {opt.self_check(row, decisions)}")
    row["coverage_only_digest"] = run.selected_digest([B])
    if opt.self_check(row, decisions) is None:
        failures += fail("an altered digest must stop the evaluation")
    return failures


def case_a_new_window_passes_the_self_check_and_one_held_only_by_it_stays_under_the_pair():
    failures = 0
    rules = {A: ("reaches-change",), B: ("shares-jvm-changed-jar",),
             C: ("shares-jvm-moved-classpath-file", "shares-jvm-changed-class"), D: ("none",)}
    decisions = {"rules": rules, "included": [A, B, C]}
    row = {"coverage_only_included": 1, "coverage_only_digest": run.selected_digest([A])}
    if opt.self_check(row, decisions) is not None:
        failures += fail(f"windows the replay does not name: {opt.self_check(row, decisions)}")
    if opt.kept(rules, opt.PAIR) != {A, B, C}:
        failures += fail(f"b and c hold a window outside the pair: {opt.kept(rules, opt.PAIR)}")
    return failures


def case_optimistic_misses_are_the_default_misses_and_those_only_the_pair_caught():
    failures = 0
    rules = {A: ("shares-jvm-changed-class",), C: ("reaches-change",), D: ("none",)}
    row = {**_row(["p.T::a", "p.T::c", "p.T::d"], rules), "missed": ["p.T::d"]}
    pair = opt.evaluate_row(row, rules, opt.PAIR)
    got = opt.cost(row, pair)
    want = {"rows": 1, "full_runs": 0, "suite": 3, "safe": 2, "optimistic": 1, "left_out": 1, "induced": 3,
            "default_missed": 1, "optimistic_missed": 2}
    if got != want:
        failures += fail(f"d missed by both, a only by the pair: {got}")
    return failures


FULL = {A: ("shares-jvm-changed-class",), B: ("shares-jvm-changed-class",), C: ("none",)}


def _sweep(root, rules, *rows, project="okio"):
    """A results directory with `rows` over one kept record of `rules`, and the evidence root."""
    results, archive = os.path.join(root, "results"), os.path.join(root, "archive")
    os.makedirs(results)
    os.makedirs(archive)
    included = [t for t, tokens in rules.items() if tokens != ("none",)]
    with open(os.path.join(archive, "kept.tsv"), "w", encoding="utf-8") as handle:
        handle.write(f"#!record-version\t2\n#!rows\t{len(rules)}\n#!outcome\tnarrowed\n#!rules\tcomplete\n")
        handle.writelines(f"{t}\t{'included' if t in included else 'excluded'}\tX\n" for t in rules)
        handle.writelines(f"#+{t}\t{','.join(tokens)}\n" for t, tokens in rules.items())
    windows = frozenset(x for ts in rules.values() for x in ts if x.startswith("shares-jvm-"))
    beneath = opt.kept(rules, windows, rounding=False)
    base = {"decision_outcome": "narrowed", "rules_basis": "complete", "decision_rows": len(rules),
            "decision_included": len(included), "coverage_only_included": len(beneath),
            "coverage_only_digest": run.selected_digest(sorted(beneath)), "induced": [], "missed": [],
            "map_task_facts": {"workers": 1}, "replay": {"map": "map", "decisions": "kept.tsv"}}
    with open(os.path.join(results, f"{project}.json"), "w", encoding="utf-8") as handle:
        json.dump({"plugin_commit": "941d581", "mutations": [
            {**base, "index": i, "target": f"T{i}.java", **row} for i, row in enumerate(rows)]}, handle)
    return results, archive


def _agent(*answers):
    return lambda rows, archive: list(answers)


def case_a_row_the_agent_runs_in_full_counts_the_whole_suite_and_misses_nothing():
    """No rule line knows a changed class that was loaded and never executed: by the lines alone the
    mode would leave both tests out and miss the failure."""
    failures = 0
    with tempfile.TemporaryDirectory() as root:
        row = {"induced": ["p.T::a", "p.T::c", "q.Unjoined::x"], "missed": ["p.T::c"]}
        report = opt.evaluate(*_sweep(root, FULL, row, {}), _agent(
            {"included": {A, B, C}, "full_run": True}, {"included": set(), "full_run": False}))
    full, narrow = report["rows"]
    want = {"rows": 1, "full_runs": 1, "suite": 3, "safe": 2, "optimistic": 3, "left_out": -1,
            "induced": 3, "default_missed": 1, "optimistic_missed": 0}
    if full["cost"] != want or full["pair"]["missed"] or not full["full_run"]:
        failures += fail(f"a full run: {full}")
    if (full["four"]["optimistic_included"], full["four"]["missed"]) != (0, 2) \
            or report["sets"]["four"]["missed"] != 2:
        failures += fail(f"the other sets are read from the rule lines alone: {full['four']}")
    if full["pair"]["gain"] >= 0 or full["pair"]["at_risk"] != 2:
        failures += fail(f"it runs a test more than the safe rule, at the same risk: {full['pair']}")
    if narrow["cost"]["optimistic"] != 0 or report["full_runs"] != 1 \
            or report["cost"]["pooled"]["full_runs"] != 1:
        failures += fail(f"one of two rows ran everything: {report['cost']['pooled']}")
    if [(d["index"], d["agent"], d["rule_lines"], d["full_run"])
            for d in report["differs"]] != [(0, 3, 0, True)]:
        failures += fail(f"the row where the rule lines answer otherwise: {report['differs']}")
    if report["problems"] or report["undecided"]:
        failures += fail(f"a full run is an answer, not a problem: {report['problems']}")
    return failures


def case_a_failure_the_agent_leaves_out_is_missed_whatever_its_rule_is_called():
    """The mode drops a window of the line-only setting too, whose rule is not one of the pair."""
    failures = 0
    vintage = "[engine:junit-vintage]/[runner:p.V]/[test:v(p.V)]"
    rules = {A: ("shares-jvm-lines-observed",), vintage: ("shares-jvm-changed-class",), C: ("none",)}
    with tempfile.TemporaryDirectory() as root:
        row = {"induced": ["p.T::a", "p.T::c"], "missed": ["p.T::c"]}
        report = opt.evaluate(*_sweep(root, rules, row), _agent({"included": set(), "full_run": False}))
    row = report["rows"][0]
    if (row["pair"]["at_risk"], row["pair"]["missed_tests"], row["cost"]["optimistic_missed"]) \
            != (1, ["p.T::a"], 2):
        failures += fail(f"a is missed by the mode, c by both: {row}")
    if (row["runner_unsaid"], report["runner_unsaid"]) != (1, 1):
        failures += fail(f"one JUnit 4 test left out, which its runner may run: {row}")
    return failures


def case_a_record_that_lost_tests_is_undecided():
    failures = 0
    for lost in ({"decision_rows": 4}, {"decision_included": 3}):
        with tempfile.TemporaryDirectory() as root:
            report = opt.evaluate(*_sweep(root, FULL, lost), _agent())
        if report["rows"] or "a part of it is lost" not in str(report["problems"]):
            failures += fail(f"{lost}: {report['problems']}")
    return failures


def case_the_agent_s_selection_is_taken_over_the_rule_lines_and_the_row_named():
    failures = 0
    rules = {A: ("shares-jvm-changed-class",), B: ("reaches-change",), C: ("none",)}
    with tempfile.TemporaryDirectory() as root:
        report = opt.evaluate(*_sweep(root, rules, {"induced": ["p.T::a"]}),
                              _agent({"included": {A, B}, "full_run": False}))
    row = report["rows"][0]
    if row["cost"]["optimistic"] != 2 or row["pair"]["missed"]:
        failures += fail(f"the agent keeps a, the rule lines do not: {row}")
    if [(d["project"], d["target"], d["agent"], d["rule_lines"], d["tests"], d["full_run"])
            for d in report["differs"]] != [("okio", "T0.java", 2, 1, 1, False)]:
        failures += fail(f"the difference is not named: {report['differs']}")
    return failures


def case_a_row_that_cannot_be_decided_is_counted_as_such_and_is_in_no_figure():
    failures = 0
    gone = {"replay": {"map": "map", "decisions": "gone.tsv"}}
    no_map = {"replay": {"map": None, "decisions": "kept.tsv"}}
    classes = {"replay": {"map": "map", "decisions": "classes.tsv"}}
    with tempfile.TemporaryDirectory() as root:
        results, archive = _sweep(root, FULL, {}, gone, no_map, classes, {})
        with open(os.path.join(archive, "kept.tsv"), encoding="utf-8") as handle:
            kept = handle.read()
        with open(os.path.join(archive, "classes.tsv"), "w", encoding="utf-8") as handle:
            handle.write("#!input.yoriwake.select.classGranularity\ttrue\n" + kept)
        report = opt.evaluate(results, archive, _agent("the kept map is gone",
                                                       {"included": set(), "full_run": False}))
        if (report["eligible"], report["undecided"], len(report["rows"])) != (5, 4, 1):
            failures += fail(f"four of five: {report['eligible']}, {report['undecided']}")
        if report["cost"]["pooled"]["rows"] != 1 or report["sets"]["pair"]["gain_rows"] != 1:
            failures += fail(f"a row without an answer is in a figure: {report['cost']['pooled']}")
        for why in ("row 0 (T0.java): the kept map is gone", "row 1 (T1.java): no readable decision record",
                    "row 2 (T2.java): no kept map", "row 3 (T3.java): selected by whole classes"):
            if not any(why in problem for problem in report["problems"]):
                failures += fail(f"{why} is not said: {report['problems']}")
        out = os.path.join(root, "report.json")
        code = opt.main(["--results", results, "--archive", archive, "--agent",
                         os.path.join(root, "no-agent"), "--out", out])
        with open(out, encoding="utf-8") as handle:
            written = json.load(handle)
    if code != opt.NONE_DECIDED or written["undecided"] != 5 or written["rows"] \
            or not any("no agent jar" in problem for problem in written["problems"]):
        failures += fail(f"without the agent no row is decided: exit {code}, {written['problems']}")
    return failures


def case_an_agent_that_does_not_give_the_record_back_gives_no_answer():
    failures = 0
    record = {"rules": FULL, "included": [A, B]}
    same = {A: "included/X", B: "included/X", C: "excluded/SKIPPED"}
    whole = dict.fromkeys(FULL, "included/FULL_RUN")
    if opt._answer(record, same, whole, None) != {"included": {A, B, C}, "full_run": True}:
        failures += fail(f"a full run: {opt._answer(record, same, whole, None)}")
    # Every test selected by its rules is no full run.
    if opt._answer(record, same, dict.fromkeys(FULL, "included/REACHES_CHANGE"), None)["full_run"]:
        failures += fail("a selection of every test was called a full run")
    more = {**same, C: "included/X"}
    for why, args in (("runs every test", (whole, whole, None)),
                      ("otherwise than the record", (more, whole, None)),
                      ("otherwise than the record", ({**same, B: "excluded/SKIPPED"}, whole, None)),
                      ("torn", (same, same, "torn")),
                      ("could not be asked", (same, {A: "included/X"}, None)), ("torn", ({}, {}, "torn"))):
        if why not in str(opt._answer(record, *args)):
            failures += fail(f"{why}: {opt._answer(record, *args)}")
    return failures


def case_the_agent_is_asked_in_both_modes_and_a_refusal_in_either_is_no_answer():
    failures = 0
    record, asked = {"rules": FULL, "included": [A, B]}, []
    same = {A: "included/X", B: "included/X", C: "excluded/SKIPPED"}
    loose = dict.fromkeys(FULL, "excluded/LOOSENED")

    def decide(rows, jar, root, inputs):
        asked.append((jar, root, inputs))
        mode = inputs["yoriwake.mode"]
        return [(*row, [], same if mode == "safe" else loose,
                 "torn" if row[0] == "torn" and mode == "optimistic" else None) for row in rows]

    saved, opt.replay_decisions.decide = opt.replay_decisions.decide, decide
    try:
        got = opt.agent_answers([("torn", {}, record), ("okio", {}, record)], "root", __file__)
    finally:
        opt.replay_decisions.decide = saved
    if asked != [(__file__, "root", {"yoriwake.mode": mode}) for mode in ("safe", "optimistic")]:
        failures += fail(f"asked {asked}")
    if got != ["torn", {"included": set(), "full_run": False}]:
        failures += fail(f"a refusal in optimistic mode alone, and an answer: {got}")
    return failures


def case_what_the_filter_keeps_on_its_own_stays_though_the_agent_is_not_asked_about_it():
    """The agent answers as the selector: a pinned test a dropped window also reached is loosened,
    and one outside every window is skipped even in safe mode."""
    failures = 0
    for rule in ("always-run", "declares-changed-path", "class-runs-whole", "depended-on"):
        record = {"rules": {A: (rule, "shares-jvm-changed-class"), B: (rule,), C: ("none",),
                            D: ("shares-jvm-changed-class",)}, "included": [A, B, D]}
        safe = {A: "included/X", B: "excluded/SKIPPED", C: "excluded/SKIPPED", D: "included/X"}
        optimistic = {**safe, A: "excluded/LOOSENED", D: "excluded/LOOSENED"}
        got = opt._answer(record, safe, optimistic, None)
        if got != {"included": {A, B}, "full_run": False}:
            failures += fail(f"{rule}: {got}")
    return failures


def case_the_agent_is_taken_out_of_the_published_plugin():
    failures = 0
    with tempfile.TemporaryDirectory() as root, tempfile.TemporaryDirectory() as work:
        published = os.path.join(root, "yoriwake-gradle-plugin", "1")
        os.makedirs(published)
        for name, entry in (("a-sources.jar", "X.java"), ("b.jar", opt.PACKED_AGENT)):
            with zipfile.ZipFile(os.path.join(published, name), "w") as jar:
                jar.writestr(entry, "agent")
        with open(os.path.join(published, "a-broken.jar"), "w") as handle:
            handle.write("no archive")
        found = opt.agent_jar(root, work)
        if found != os.path.join(work, opt.PACKED_AGENT) or os.path.getsize(found) != len("agent"):
            failures += fail(f"the agent inside the plugin: {found}")
        if opt.agent_jar(found, work) != found or opt.agent_jar(os.path.join(root, "gone"), work) is not None:
            failures += fail("a jar is taken as it is, and a missing path is no jar")
    return failures


def _results(directory, files):
    for name, commit in files.items():
        with open(os.path.join(directory, f"{name}.json"), "w", encoding="utf-8") as handle:
            json.dump({"plugin_commit": commit, "mutations": []}, handle)


def case_results_at_two_plugin_commits_are_refused_naming_both():
    failures = 0
    with tempfile.TemporaryDirectory() as directory:
        _results(directory, {"a": "941d581", "b": "730fc6f"})
        try:
            opt.corpus(directory)
            failures += fail("two commits must be refused")
        except SystemExit as refusal:
            if "941d581: a.json" not in str(refusal) or "730fc6f: b.json" not in str(refusal):
                failures += fail(f"the refusal names each file: {refusal}")
    return failures


def case_fixtures_are_dropped_and_the_commit_named():
    failures = 0
    with tempfile.TemporaryDirectory() as directory:
        _results(directory, {"demo": "941d581", "okio": "941d581"})
        files, commit = opt.corpus(directory)
    if [p for p, _ in files] != ["okio"] or commit != "941d581":
        failures += fail(f"demo is a fixture: {files}, {commit}")
    return failures


CASES = (case_a_failure_only_a_loosened_window_selected_is_missed_and_one_with_coverage_is_not,
         case_a_failure_no_decided_test_names_is_at_risk_and_missed,
         case_class_rounding_keeps_a_sibling_only_while_its_class_has_a_test_that_stays,
         case_a_class_that_runs_whole_stays_with_no_sibling_selected_and_under_any_loosened_set,
         case_an_xml_key_of_a_nested_class_joins_every_class_that_may_have_run_it,
         case_failures_join_through_escapes_nested_classes_templates_and_display_names,
         case_a_project_under_ten_at_risk_does_not_count_toward_the_ten_project_minimum,
         case_the_self_check_fails_on_an_altered_coverage_only_digest,
         case_a_new_window_passes_the_self_check_and_one_held_only_by_it_stays_under_the_pair,
         case_optimistic_misses_are_the_default_misses_and_those_only_the_pair_caught,
         case_a_row_the_agent_runs_in_full_counts_the_whole_suite_and_misses_nothing,
         case_a_failure_the_agent_leaves_out_is_missed_whatever_its_rule_is_called,
         case_a_record_that_lost_tests_is_undecided,
         case_the_agent_s_selection_is_taken_over_the_rule_lines_and_the_row_named,
         case_a_row_that_cannot_be_decided_is_counted_as_such_and_is_in_no_figure,
         case_an_agent_that_does_not_give_the_record_back_gives_no_answer,
         case_the_agent_is_asked_in_both_modes_and_a_refusal_in_either_is_no_answer,
         case_what_the_filter_keeps_on_its_own_stays_though_the_agent_is_not_asked_about_it,
         case_the_agent_is_taken_out_of_the_published_plugin,
         case_results_at_two_plugin_commits_are_refused_naming_both,
         case_fixtures_are_dropped_and_the_commit_named)


def test_optimistic_replay():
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
