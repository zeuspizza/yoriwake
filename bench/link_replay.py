"""
Of the failures a sweep's edits caused, how many `last-run.json` links to the change: the figure the
yoriwake action prints beside the failing tests it finds no link for. It reads a sweep's merged
shared-arm results (every file at one plugin commit, fixtures left out) and each narrowed row's kept
decision record, and builds nothing.

- A test is linked when its rule line says that it or its class's setup ran a changed class, or that
  it declares a changed file; and when another test of its outermost class is linked so. Having shared a JVM with the
  change is no link: nearly every test of a suite has.
- A failure joins to its decided tests as in `optimistic_replay.py`, and is linked when one of them
  is. One the map did not know is counted as new, and one that joins to nothing as unjoined: neither
  is a failure without a link.
- `linked_tests` is the same rule over every decided test: how often a failure that has nothing to do
  with the change would be linked to it all the same.

A row whose record cannot be read is named in `problems` and counted in nothing; the run exits 1.

    python3 bench/link_replay.py --results <merged shared files> --archive <evidence root>

Writes `link-replay.json` (or `--out`), also when it exits 1.
"""

import argparse
import collections
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import optimistic_replay as replay  # noqa: E402
import run  # noqa: E402

REPORT = "link-replay.json"
LINK_RULES = frozenset({"reaches-change", "own-class-changed", "changed-bytes", "class-setup",
                        "declares-changed-path"})
NOT_IN_MAP = "not-in-map"
FIELDS = ("rows", "failures", "own_rule", "class_rule", "no_link", "no_link_shared_jvm", "new",
          "unjoined", "tests", "linked_tests")


def linked_tests(rules):
    """`(own, all)`: the tests a rule of their own links, and those with a linked test in their
    outermost class beside them."""
    own = {test for test, tokens in rules.items() if not LINK_RULES.isdisjoint(tokens)}
    classes = {replay.rounding_class(test) for test in own} - {None}
    return own, own | {test for test in rules if replay.rounding_class(test) in classes}


def evaluate_row(row, rules):
    """One row's counts, and its failures without a link."""
    own, linked = linked_tests(rules)
    joiner = replay.Joiner(rules, run.sweep_data.names_runners(row))
    counts = dict.fromkeys(FIELDS, 0)
    counts.update(rows=1, tests=len(rules), linked_tests=len(linked))
    without = []
    for failure in row.get("induced") or []:
        counts["failures"] += 1
        tests = joiner.join(failure)[1]
        if not tests:
            counts["unjoined"] += 1
        elif not own.isdisjoint(tests):
            counts["own_rule"] += 1
        elif not linked.isdisjoint(tests):
            counts["class_rule"] += 1
        elif all(NOT_IN_MAP in rules[test] for test in tests):
            counts["new"] += 1
        else:
            counts["no_link"] += 1
            counts["no_link_shared_jvm"] += any(
                rule.startswith(run.SHARES_JVM_RULE_PREFIX) for test in tests for rule in rules[test])
            without.append(failure)
    return counts, without


def evaluate(results_dir, archive):
    files, commit = replay.corpus(results_dir)
    projects = collections.defaultdict(lambda: dict.fromkeys(FIELDS, 0))
    problems, without = [], []
    for project, data in files:
        for row in data.get("mutations") or []:
            if not replay.eligible(row):
                continue
            path = (row.get("replay") or {}).get("decisions")
            decisions = run.read_kept_decisions(os.path.join(archive, path)) if path else None
            if not decisions or decisions.get("rules") is None:
                problems.append(f"{project} row {row.get('index')}: no readable decision record")
                continue
            counts, failures = evaluate_row(row, decisions["rules"])
            for field, value in counts.items():
                projects[project][field] += value
            without += [{"project": project, "index": row.get("index"), "failure": failure}
                        for failure in failures]
    return {"plugin_commit": commit, "problems": problems, "without_link": without,
            "per_project": dict(sorted(projects.items())),
            "pooled": {field: sum(counts[field] for counts in projects.values()) for field in FIELDS}}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--results", required=True,
                        help="a sweep's merged shared-arm results directory")
    parser.add_argument("--archive", required=True,
                        help="where the rows' kept records resolve (their `replay.decisions` paths)")
    parser.add_argument("--out", default=REPORT)
    args = parser.parse_args(argv)
    report = evaluate(args.results, args.archive)
    with open(args.out, "w", encoding="utf-8") as handle:
        json.dump(report, handle, indent=1, sort_keys=True)
    pooled = report["pooled"]
    print(f"plugin {report['plugin_commit']}: {pooled['no_link']} of {pooled['failures']} caused "
          f"failures have no link ({pooled['no_link_shared_jvm']} of them shared a JVM with the "
          f"change); {pooled['new']} new, {pooled['unjoined']} unjoined, over {pooled['rows']} rows")
    if pooled["tests"]:
        print(f"linked: {100 * pooled['linked_tests'] / pooled['tests']:.1f}% of all decided tests")
    for project, counts in report["per_project"].items():
        if counts["no_link"] or counts["new"] or counts["unjoined"]:
            print(f"  {project}: {counts['no_link']} of {counts['failures']} without a link, "
                  f"{counts['new']} new, {counts['unjoined']} unjoined")
    if report["problems"]:
        print("not counted:", *report["problems"], sep="\n  ")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
