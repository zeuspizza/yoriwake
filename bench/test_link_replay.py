"""Tests for `link_replay.py`: which failures a rule of the test's own, or of its class, links, and
what is counted apart from a failure without a link.

Cases return a count of failed checks; one `test_*` entry point asserts.

    python3 bench/test_link_replay.py
"""

import contextlib
import io
import json
import os
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import link_replay  # noqa: E402
import run  # noqa: E402


def fail(message):
    print(f"  FAIL: {message}")
    return 1


def _id(klass, method, kind="method"):
    return f"[engine:junit-jupiter]/[class:{klass}]/[{kind}:{method}()]"


NESTED = "[engine:junit-jupiter]/[class:p.T]/[nested-class:In]/[method:n()]"
RULES = {
    _id("p.Own", "a"): ("reaches-change",),
    _id("p.Own", "b"): ("shares-jvm-changed-class", "class-granularity"),
    _id("p.T", "a"): ("declares-changed-path",),
    NESTED: ("none",),
    _id("p.Shared", "a"): ("shares-jvm-changed-bytes",),
    _id("p.Alone", "a"): ("outcome-not-successful",),
    _id("p.New", "a"): ("not-in-map",),
    _id("p.Each", "a(int)", "test-template"): ("class-setup",),
}


def case_each_outcome_is_counted_once():
    failures = 0
    counts, without = link_replay.evaluate_row({"induced": [
        "p.Own::a", "p.Own::b", "p.T::a", "p.T$In::n", "p.Shared::a", "p.Alone::a", "p.New::a",
        "q.Gone::a", "p.Each::a(int)[2]"]}, RULES)
    wanted = {"rows": 1, "failures": 9, "own_rule": 3, "class_rule": 2, "no_link": 2,
              "no_link_shared_jvm": 1, "new": 1, "unjoined": 1, "tests": 8, "linked_tests": 5}
    if counts != wanted:
        failures += fail(f"counts {counts}, expected {wanted}")
    if without != ["p.Shared::a", "p.Alone::a"]:
        failures += fail(f"without a link: {without}")
    return failures


def case_every_link_rule_and_no_other_links():
    failures = 0
    for rule, links in (("reaches-change", True), ("own-class-changed", True), ("changed-bytes", True),
                        ("class-setup", True), ("declares-changed-path", True), ("none", False),
                        ("shares-jvm-changed-class", False), ("class-granularity", False),
                        ("not-in-map", False)):
        own, linked = link_replay.linked_tests({_id("p.T", "a"): (rule,)})
        if bool(own) is not links or own != linked:
            failures += fail(f"{rule} links: {bool(own)}, expected {links}")
    return failures


def case_a_row_without_a_record_is_a_problem_and_is_not_counted():
    failures = 0
    row = {"decision_outcome": "narrowed", "rules_basis": "complete", "induced": ["p.Shared::a"]}
    rows = [{**row, "index": 1, "replay": {"decisions": "good"}},
            {**row, "index": 2, "replay": {"decisions": "gone"}}, {**row, "index": 3},
            {**row, "index": 4, "decision_outcome": "full-run", "replay": {"decisions": "good"}}]
    read = run.read_kept_decisions
    run.read_kept_decisions = lambda path: {"rules": RULES} if path.endswith("good") else None
    try:
        with tempfile.TemporaryDirectory() as root, contextlib.redirect_stdout(io.StringIO()) as out:
            with open(os.path.join(root, "guest.json"), "w", encoding="utf-8") as handle:
                json.dump({"plugin_commit": "abc", "mutations": rows}, handle)
            report = os.path.join(root, "report")
            code = link_replay.main(["--results", root, "--archive", root, "--out", report])
            with open(report, encoding="utf-8") as handle:
                data = json.load(handle)
    finally:
        run.read_kept_decisions = read
    if code != 1 or data["problems"] != [f"guest row {n}: no readable decision record" for n in (2, 3)]:
        failures += fail(f"exit {code}, problems {data['problems']}")
    if data["pooled"]["rows"] != 1 or data["pooled"]["no_link"] != 1:
        failures += fail(f"pooled {data['pooled']}")
    if data["without_link"] != [{"project": "guest", "index": 1, "failure": "p.Shared::a"}]:
        failures += fail(f"without a link: {data['without_link']}")
    if "abc: 1 of 1 caused failures have no link (1 of them" not in out.getvalue():
        failures += fail(f"printed {out.getvalue()}")
    return failures


def case_a_whole_report_exits_0_and_names_the_projects_with_failures_not_linked():
    failures = 0
    row = {"decision_outcome": "narrowed", "rules_basis": "complete", "index": 1,
           "replay": {"decisions": "kept"}}
    read = run.read_kept_decisions
    try:
        for rules, code, wanted, absent in (
                (RULES, 0, ("linked: 62.5% of all decided tests", "guest: 1 of 2 without a link"), "clean:"),
                ({}, 0, ("guest: 0 of 2 without a link, 0 new, 2 unjoined",), "linked:"),
                (None, 1, ("not counted:", "guest row 1"), "linked:")):
            run.read_kept_decisions = lambda path: {"rules": rules}
            with tempfile.TemporaryDirectory() as root, contextlib.redirect_stdout(io.StringIO()) as out:
                for name, induced in (("guest", ["p.Shared::a", "p.Own::a"]), ("clean", [])):
                    with open(os.path.join(root, f"{name}.json"), "w", encoding="utf-8") as handle:
                        json.dump({"mutations": [{**row, "induced": induced}]}, handle)
                got = link_replay.main(["--results", root, "--archive", root,
                                        "--out", os.path.join(root, "report")])
            printed = out.getvalue()
            if got != code or absent in printed.split("not counted:")[0] \
                    or any(line not in printed for line in wanted):
                failures += fail(f"rules {rules and len(rules)}: exit {got}, printed {printed}")
    finally:
        run.read_kept_decisions = read
    return failures


CASES = (case_each_outcome_is_counted_once,
         case_every_link_rule_and_no_other_links,
         case_a_row_without_a_record_is_a_problem_and_is_not_counted,
         case_a_whole_report_exits_0_and_names_the_projects_with_failures_not_linked)


def test_link_replay():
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
