"""Tests for `history_replay.py`: the walk over consecutive commits, its counts, shards and merge.

Builds are stubbed: each commit's runs are described by the tests they ran and failed. Git
fixtures in a temporary directory for the window. Cases return a count of failed checks; one
`test_*` entry point asserts.

    python3 bench/test_history_replay.py
"""

import json
from collections import Counter
import os
import shutil
import sys
import tempfile
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import history_replay as hr  # noqa: E402
from test_revert import Repo, fail  # noqa: E402

TMP = []
SUITE = ["T::a", "T::b", "T::c", "U::d"]


def report(ran, failed=(), counts=None):
    result = hr.Report()
    for test in ran:
        cls, name = test.split("::")
        result.counts[(cls, name)] = (counts or {}).get(test, 1)
    result.failures.update(tuple(test.split("::")) for test in failed)
    return result


class Stubs:
    """Runs per commit: `full[sha]` is `(status, failed)`, `selected[sha]` the tests the selecting
    run ran (the whole suite when absent); `flaky` passes alone; `staging` refuses commits."""

    def __init__(self, full=None, selected=None, flaky=(), staging=(), explain=None, clock=None,
                 query=None, records=None):
        self.full, self.selected = full or {}, selected or {}
        self.flaky, self.staging, self.explained = set(flaky), set(staging), explain
        self.queried, self.records = query, records or {}
        self.at, self.calls, self.clock = None, [], clock

    def prepare(self, sha):
        self.calls.append(("prepare", sha))
        if sha in self.staging:
            return None
        self.at = sha
        return f"staged-{sha}"

    def record(self):
        self.calls.append(("record", self.at))
        status, failed = self.full.get(self.at, (hr.OK, ()))
        if self.clock is not None:
            self.clock.now += 10
        return hr.Arm(status, report(SUITE if status == hr.OK else [], failed), 1.0)

    def select(self, base):
        self.calls.append(("select", self.at, base))
        status, failed = self.full.get(self.at, (hr.OK, ()))
        ran = self.selected.get(self.at, SUITE)
        return hr.Arm(hr.OK if status == hr.OK else status,
                      report(ran, [t for t in failed if t in ran]), 1.0,
                      records=self.records.get(self.at))

    def explain(self, base):
        self.calls.append(("explain", self.at, base))
        return (self.explained or {}).get(self.at)

    def query(self, base):
        self.calls.append(("query", self.at, base))
        return (self.queried or {}).get(self.at)

    def rerun_alone(self, test, module):
        self.calls.append(("alone", f"{test[0]}::{test[1]}"))
        return f"{test[0]}::{test[1]}" in self.flaky


class Clock:
    def __init__(self):
        self.now = 0.0

    def __call__(self):
        return self.now


def pairs(*names):
    shas = ["p0", *names]
    return [{"sha": sha, "parent": shas[i]} for i, sha in enumerate(names)]


def walk(stubs, window, budget=1e9, clock=None, explain=False, query=False):
    return hr.walk(window, prepare=stubs.prepare, record=stubs.record, select=stubs.select,
                   rerun_alone=stubs.rerun_alone, budget_seconds=budget,
                   explain=stubs.explain if explain else None,
                   query=stubs.query if query else None,
                   clock=clock or Clock())


def case_three_commits_are_three_measured_pairs_after_one_recording_at_the_parent():
    failures = 0
    stubs = Stubs()
    initial, rows = walk(stubs, pairs("c1", "c2", "c3"))
    if initial.get("sha") != "p0" or initial.get("status") != hr.OK:
        failures += fail(f"the walk did not start with a recording at the parent: {initial}")
    if [row["outcome"] for row in rows] != [hr.MEASURED] * 3:
        failures += fail(f"three commits did not give three measured pairs: {rows}")
    if [c for c in stubs.calls if c[0] == "record"][0] != ("record", "p0"):
        failures += fail(f"the first recording was not at the parent: {stubs.calls}")
    if sum(1 for c in stubs.calls if c[0] == "record") != 4:
        failures += fail("each commit did not record once after its selecting run")
    return failures


def case_the_walk_prints_its_commits_counted_as_each_ends():
    """The initial recording's minutes, then a counted line per commit 30 seconds apart."""
    import io  # noqa: PLC0415
    clock, out = Clock(), io.StringIO()

    class Slow(Stubs):
        def record(self):
            clock.now += 60
            return super().record()

    stubs = Slow()
    hook = hr.commit_lines("okio", 3, 120, clock=clock, out=out)
    hr.walk(pairs("c1", "c2", "c3"), prepare=stubs.prepare, record=stubs.record,
            select=stubs.select, rerun_alone=stubs.rerun_alone, budget_seconds=1e9, clock=clock,
            progress=hook)
    lines = out.getvalue().splitlines()
    expected = ["progress: okio walk, of a 120 min budget: [--------------------] 0/3 commits, 1 min",
                "progress: okio walk, of a 120 min budget: [######--------------] 1/3 commits, 2 min, ~4 min left",
                "progress: okio walk, of a 120 min budget: [#############-------] 2/3 commits, 3 min, ~2 min left",
                "progress: okio walk, of a 120 min budget: [####################] 3/3 commits, 4 min"]
    return 0 if lines == expected else fail(f"the walk printed {lines}")


def case_a_failure_new_at_the_commit_is_missed_only_when_not_selected():
    failures = 0
    stubs = Stubs(full={"c1": (hr.OK, ["T::b"]), "c2": (hr.OK, ["T::c"])},
                  selected={"c1": ["T::a"], "c2": ["T::c"]})
    _, rows = walk(stubs, pairs("c1", "c2"))
    if rows[0]["missed"] != ["T::b"] or rows[0]["at_risk"] != ["T::b"]:
        failures += fail(f"an unselected new failure was not missed: {rows[0]}")
    if rows[1]["missed"] or rows[1]["at_risk"] != ["T::c"]:
        failures += fail(f"a selected new failure was missed: {rows[1]}")
    return failures


def case_a_nested_test_several_classes_inherit_is_undetermined_unless_the_runs_settle_it():
    """The report names every run of it by the class that declares it: `N$I::i`, once per class."""
    failures = 0
    key, other = ("N$I", "i"), ("T", "a")

    def arm(runs, failing):
        result = hr.Report()
        result.counts.update({key: runs, other: 1} if runs else {other: 1})
        if failing:
            result.failures[key] = failing
        return result

    asked = []

    def alone(test, _, runs=1):
        asked.append((test, runs))
        return runs == 1

    # (runs, failing) of the selecting run, the commit and its parent; the list the test is in.
    for selected, full, parent, expected in (
            ((1, 1), (2, 2), (2, 1), "undetermined"),   # one failed before, the other is new
            ((1, 1), (2, 1), (2, 1), "undetermined"),   # the same one, or the other
            ((1, 0), (2, 1), (2, 0), "undetermined"),   # new, and one of the two did not run
            ((0, 0), (2, 1), (2, 0), "missed"),         # new, and neither ran
            ((2, 1), (2, 1), (2, 0), "caught"),         # new, and both ran
            ((1, 1), (2, 2), (2, 2), "both"),           # both failed before
            ((1, 1), (3, 3), (2, 2), "undetermined"),   # a third class inherits it now
            ((0, 0), (1, 1), (1, 0), "flaky"),          # one class only: re-run alone, as any test
            ((1, 1), (1, 1), (1, 1), "both")):
        fields = hr.measure(arm(*selected), arm(*full), arm(*parent), alone)
        got = ("both" if fields["failing_both"] else "missed" if fields["missed"]
               else "undetermined" if fields["undetermined"] else "flaky" if fields["flaky"]
               else "caught" if fields["at_risk"] else "nothing")
        if got != expected or fields["undetermined"] and fields["at_risk"]:
            failures += fail(f"selected {selected}, full {full}, parent {parent}: {got}, "
                             f"expected {expected}")
    # A key several classes share is settled only by a re-run that ran them all.
    if asked != [(key, 2), (key, 1)]:
        failures += fail(f"the lone re-runs asked for {asked}")
    # A test outside a nested class keeps its answer however often a name repeats.
    plain = hr.Report()
    plain.counts[other] = 2
    plain.failures[other] = 1
    if hr.measure(arm(0, 0), plain, plain, alone)["undetermined"]:
        failures += fail("a repeated name of a top-level class was undetermined")
    return failures


def case_an_undetermined_failure_reaches_the_sums_the_page_and_the_isolated_arm():
    failures = 0
    full, parent, selected = hr.Report(), hr.Report(), hr.Report()
    for result, failing in ((full, 1), (parent, 0), (selected, 0)):
        result.counts[("N$I", "i")] = 1 if result is selected else 2
        if failing:
            result.failures[("N$I", "i")] = failing
    fields = hr.measure(selected, full, parent, lambda *_: False)
    row = {"sha": "c1", "parent": "p0", "outcome": hr.MEASURED, **fields}
    isolated = hr._isolated({"select": lambda base: hr.Arm(hr.OK, selected),
                             "record": lambda: hr.Arm(hr.OK)}, "p0", True, row,
                            hr.Arm(hr.OK, full), parent, lambda *_: False)
    if isolated.get("undetermined") != ["N$I::i"]:
        failures += fail(f"the isolated arm lost an undetermined failure: {isolated}")
    totals = hr.sums([row])
    if (totals["undetermined"], totals["at_risk"], totals["missed"]) != (1, 0, 0):
        failures += fail(f"the sums of an undetermined failure: {totals}")
    page = hr.page({"missing": [], "caveats": [], "projects": {"demo": {"sums": totals, "first": "p0", "last": "c1"}}})
    if "cannot tell apart, in neither count: demo 1." not in page:
        failures += fail("the page does not name an undetermined failure")
    return failures


def case_optimistic_leaves_out_an_inherited_nested_test_by_the_name_its_report_has():
    """`Sub` inherits `Base`'s nested `I`; ids from before JUnit 5.14.5 and 6.2 do not say so."""
    failures = 0
    key, engine = ("p.Base$I", "i"), "[engine:junit-jupiter]/[class:p."
    old, new = f"{engine}Sub]/[nested-class:I]/[method:i()]", f"{engine}Sub]/[fq-nested-class:p.Base$I]/[method:i()]"

    def arm(runs, failing=0, *others):
        result = hr.Report()
        result.counts.update({key: runs, **dict.fromkeys(others, 1)})
        if failing:
            result.failures[key] = failing
        return result

    for name, test in (("old", old), ("new", new)):
        ask = [{"loosened": [{"test": test}]}]
        # An abstract Base: the one run of the key is Sub's, and optimistic mode drops it.
        got = hr.measure(arm(1, 1), arm(1, 1), arm(1), lambda *_: False, ask)["optimistic"]
        if (got["missed"], got["undetermined"], got["executions"]) != (["p.Base$I::i"], [], 0):
            failures += fail(f"{name} id, one class running it: {got}")
        # Base runs it too, and only one of the two is dropped: which one failed is unsaid.
        got = hr.measure(arm(2, 1), arm(2, 1), arm(2), lambda *_: False, ask)["optimistic"]
        if (got["missed"], got["undetermined"], got["executions"]) != ([], ["p.Base$I::i"], 1):
            failures += fail(f"{name} id, two classes running it: {got}")
    # An own nested class of the same simple name is not touched by another's id.
    other = ("p.T$I", "i")
    own = f"{engine}T]/[nested-class:I]/[method:i()]"
    got = hr.measure(arm(1, 1, other), arm(1, 1, other), arm(1, 0, other), lambda *_: False,
                     [{"loosened": [{"test": own}]}])["optimistic"]
    if got["missed"] or got["undetermined"] or got["executions"] != 1:
        failures += fail(f"another nested class of the same name: {got}")
    return failures


def case_a_test_new_at_the_commit_that_fails_unselected_is_missed_and_at_risk():
    failures = 0

    class New(Stubs):
        def record(self):
            arm = super().record()
            if self.at == "c1":
                arm.report.counts[("N", "new")] = 1
                arm.report.failures[("N", "new")] = 1
            return arm

    stubs = New(full={"c1": (hr.OK, ["T::a"])}, selected={"c1": ["T::b"]})
    _, rows = walk(stubs, pairs("c1"))
    if rows[0]["at_risk"] != ["N::new", "T::a"] or rows[0]["missed"] != ["N::new", "T::a"]:
        failures += fail(f"a new failing test was not at risk and missed: {rows[0]}")
    return failures


def case_a_missed_test_that_passes_alone_is_flaky_and_not_counted():
    failures = 0
    stubs = Stubs(full={"c1": (hr.OK, ["T::b", "T::c"])}, selected={"c1": ["T::a"]},
                  flaky=["T::b"])
    _, rows = walk(stubs, pairs("c1"))
    if rows[0]["missed"] != ["T::c"] or rows[0]["flaky"] != ["T::b"]:
        failures += fail(f"the flaky test was counted or the other dropped: {rows[0]}")
    if hr.sums(rows)["missed"] != 1 or hr.sums(rows)["flaky"] != 1:
        failures += fail(f"the sums count the flaky test: {hr.sums(rows)}")
    return failures


def case_a_test_failing_at_parent_and_commit_is_counted_apart():
    failures = 0
    stubs = Stubs(full={"p0": (hr.OK, ["T::c"]), "c1": (hr.OK, ["T::c"])},
                  selected={"c1": ["T::a"]})
    _, rows = walk(stubs, pairs("c1"))
    if rows[0]["missed"] or rows[0]["at_risk"] or rows[0]["failing_both"] != 1:
        failures += fail(f"a test failing at both was missed or not counted apart: {rows[0]}")
    if ("alone", "T::c") in stubs.calls:
        failures += fail("a test failing at both was re-run as a candidate miss")
    return failures


def case_an_unbuildable_commit_excludes_it_and_the_next_and_records_again():
    failures = 0
    stubs = Stubs(full={"c2": (hr.BUILD_FAILED, ())})
    _, rows = walk(stubs, pairs("c1", "c2", "c3", "c4"))
    got = [(row["outcome"], row.get("reason")) for row in rows]
    want = [(hr.MEASURED, None), (hr.EXCLUDED, "does-not-build"),
            (hr.EXCLUDED, "parent-did-not-build"), (hr.MEASURED, None)]
    if got != want:
        failures += fail(f"outcomes after an unbuildable commit: {got}")
    if ("select", "c3", "staged-c2") in stubs.calls or ("record", "c3") not in stubs.calls:
        failures += fail(f"the walk did not record again at the next buildable commit: {stubs.calls}")
    if ("select", "c4", "staged-c3") not in stubs.calls:
        failures += fail("the pair after the re-recording did not select against it")
    return failures


def case_a_timed_out_full_run_is_excluded_and_so_is_the_next_pair():
    failures = 0
    stubs = Stubs(full={"c1": (hr.TIMED_OUT, ())})
    _, rows = walk(stubs, pairs("c1", "c2"))
    if [row.get("reason") for row in rows] != ["timed-out", "parent-timed-out"]:
        failures += fail(f"a timed-out full run: {rows}")
    return failures


def case_a_commit_the_harness_cannot_stage_is_excluded():
    failures = 0
    stubs = Stubs(staging=["c1"])
    _, rows = walk(stubs, pairs("c1", "c2"))
    if [row.get("reason") for row in rows] != ["not-staged", "parent-not-staged"]:
        failures += fail(f"an unstaged commit: {rows}")
    return failures


def case_the_selecting_run_bases_on_the_parent_as_staged():
    failures = 0
    stubs = Stubs()
    walk(stubs, pairs("c1", "c2"))
    selects = [c for c in stubs.calls if c[0] == "select"]
    if selects != [("select", "c1", "staged-p0"), ("select", "c2", "staged-c1")]:
        failures += fail(f"the selecting runs' bases were not the staged parents: {selects}")
    return failures


def case_the_budget_ends_the_shard_and_counts_the_rest():
    failures = 0
    clock = Clock()
    stubs = Stubs(clock=clock)
    _, rows = walk(stubs, pairs("c1", "c2", "c3", "c4"), budget=35, clock=clock)
    if [row.get("reason") for row in rows] != [None, None, "budget", "budget"]:
        failures += fail(f"the budget did not end the shard: {rows}")
    if hr.sums(rows)["excluded"] != {"budget": 2} or not hr.sums(rows)["sums"]:
        failures += fail(f"the budget's pairs were not counted: {hr.sums(rows)}")
    return failures


def case_a_commit_that_would_outrun_the_budget_is_not_started():
    """Commits of 62 minutes after a 42-minute initial recording, a 296-minute budget: the fifth
    would start at 290 minutes and end past the budget, so it is counted `budget` instead."""
    clock = Clock()

    class Timed(Stubs):
        def record(self):
            arm = super().record()
            # The initial recording takes 42 minutes; each commit's two runs 62 together.
            minutes = 42 if self.at == "p0" else 31
            clock.now += minutes * 60
            return hr.Arm(arm.status, arm.report, minutes * 60.0)

        def select(self, base):
            clock.now += 31 * 60
            return super().select(base)

    names = [f"c{i}" for i in range(1, 7)]
    _, rows = walk(Timed(), pairs(*names), budget=296 * 60, clock=clock)
    started = [row for row in rows if row.get("reason") != "budget"]
    if len(started) != 4 or len(rows) != 6:
        return fail(f"{len(started)} commits started of a 296-minute budget, wanted 4: "
                    f"{[(r['sha'], r.get('reason'), r.get('seconds')) for r in rows]}")
    return 0


def case_executions_count_each_invocation_and_a_forced_run_counts_the_suite():
    failures = 0
    directory = tempfile.mkdtemp(prefix="history-replay-")
    TMP.append(directory)
    path = os.path.join(directory, "TEST-P.xml")
    with open(path, "w", encoding="utf-8") as handle:
        handle.write('<testsuite><testcase classname="P" name="p[1]"/>'
                     '<testcase classname="P" name="p[2]"/><testcase classname="P" name="r()"/>'
                     '<testcase classname="P" name="r()"/>'
                     '<testcase classname="P" name="s"><skipped/></testcase>'
                     '<testcase classname="P" name="f"><failure/></testcase></testsuite>')
    read = hr.read_reports([path], 0)
    if read.executions != 5 or read.skipped != 1 or read.failed != {("P", "f")}:
        failures += fail(f"executions {read.executions}, skipped {read.skipped}, "
                         f"failed {read.failed}")
    if hr.read_reports([path], os.path.getmtime(path) + 10).executions != 0:
        failures += fail("a report older than the run was read")
    stubs = Stubs()
    _, rows = walk(stubs, pairs("c1"))
    if rows[0]["selected_executions"] != rows[0]["full_executions"] or rows[0]["narrowed"]:
        failures += fail(f"a selecting run that ran everything did not count the suite: {rows[0]}")
    return failures


def case_sums_add_up_and_the_share_is_over_measured_pairs():
    failures = 0
    stubs = Stubs(full={"c2": (hr.BUILD_FAILED, ())}, selected={"c1": ["T::a"], "c4": ["T::a"]})
    _, rows = walk(stubs, pairs("c1", "c2", "c3", "c4"))
    s = hr.sums(rows)
    if (s["drawn"], s["measured"], s["narrowed"]) != (4, 2, 2) or not s["sums"]:
        failures += fail(f"the sums: {s}")
    if (s["selected_executions"], s["full_executions"], s["skipped_share"]) != (2, 8, 0.75):
        failures += fail(f"the share is not over the measured pairs: {s}")
    rows.append({"sha": "x", "outcome": hr.EXCLUDED, "reason": "unheard-of"})
    if hr.sums(rows)["sums"]:
        failures += fail("a reason outside the vocabulary still adds up")
    return failures


def case_optimistic_leaves_out_the_loosened_tests_from_the_safe_run():
    failures = 0
    loosened = {"loosened": [{"test": "[engine:junit-jupiter]/[class:T]/[method:b()]"},
                             {"test": "[engine:junit-jupiter]/[class:U]"}]}
    stubs = Stubs(full={"c1": (hr.OK, ["T::b"])}, explain={"c1": [loosened]})
    _, rows = walk(stubs, pairs("c1", "c2"), explain=True)
    first = rows[0]["optimistic"]
    if first != {"executions": 2, "loosened": 2, "missed": ["T::b"], "flaky": [],
                 "undetermined": []}:
        failures += fail(f"the optimistic decision: {first}")
    if rows[0]["missed"]:
        failures += fail("the optimistic miss leaked into the safe row")
    inherited = "[engine:junit-jupiter]/[class:p.O]/[fq-nested-class:p.Base$N]/[method:i()]"
    ran = {("p.Base$N", "i"), ("p.O$N", "i")}
    keys = hr.loosened_keys([{"loosened": [{"test": inherited}]}],
                            report([f"{cls}::{name}" for cls, name in ran]))
    if keys != ({("p.Base$N", "i")}, {}):
        failures += fail(f"an inherited nested test is loosened by the key {keys}")
    if rows[1]["optimistic"] != {"unanswered": True}:
        failures += fail(f"an unanswered ask was not said: {rows[1]['optimistic']}")
    s = hr.sums(rows)["optimistic"]
    if (s["answered"], s["executions"], s["missed"], s["at_risk"]) != (1, 2, 1, 1):
        failures += fail(f"the optimistic sums: {s}")
    return failures


def _recorded(**outcomes):
    """A selecting run's records by map: `None` for a map it left no record of."""
    return {name: outcome and {"notes": {"outcome": outcome}, "decided": [], "included": [],
                               "verdicts": Counter(), "rules": None}
            for name, outcome in outcomes.items()}


def _whole(name, kind="no-coverage-for-changed"):
    return {"fullRun": True, "fullRunKind": kind, "map": name}


def case_a_commit_optimistic_mode_runs_in_full_counts_as_the_full_run():
    """The safe run left tests out; the mode, asked about a changed class that was loaded and never
    executed, answers that every test runs."""
    failures = 0
    narrow = {"fullRun": False, "map": "m", "loosened": []}
    ran = {"c1": ["T::a"], "c2": ["T::a"], "c3": ["T::a"], "c4": ["T::a"]}
    stubs = Stubs(full={"c1": (hr.OK, ["T::b"])}, selected=ran,
                  records={"c1": _recorded(m="narrowed"), "c2": _recorded(m="narrowed"),
                           "c3": _recorded(m="narrowed", n="full-run"),
                           "c4": _recorded(m="narrowed", n="narrowed")},
                  explain={"c1": [_whole("m")], "c2": [narrow], "c3": [narrow, _whole("n")],
                           "c4": [narrow, _whole("n")]})
    _, rows = walk(stubs, pairs("c1", "c2", "c3", "c4"), explain=True)
    if rows[0]["selected_executions"] != 1 or rows[0]["missed"] != ["T::b"]:
        failures += fail(f"the safe run ran one test and missed b: {rows[0]}")
    if rows[0]["optimistic"] != {"executions": 4, "loosened": 0, "missed": [], "flaky": [],
                                 "undetermined": [], "full_run": True}:
        failures += fail(f"a full run: {rows[0]['optimistic']}")
    if rows[2]["optimistic"].get("executions") != 1:
        failures += fail(f"n ran everything in the selecting run too: {rows[2]['optimistic']}")
    if rows[3]["optimistic"].get("cause") != "partly-widened":
        failures += fail(f"what n adds is unsaid: {rows[3]['optimistic']}")
    s = hr.sums(rows)["optimistic"]
    if (s["answered"], s["executions"], s["full_executions"], s["full_runs"], s["missed"]) \
            != (3, 6, 12, 1, 0) or s["unanswered"] != {"partly-widened": 1}:
        failures += fail(f"one full run of four tests and two of a single test: {s}")
    return failures


def case_only_a_full_run_the_mode_adds_to_every_map_is_the_full_run():
    failures = 0
    narrow = {"fullRun": False, "map": "n", "loosened": []}
    loose = {**narrow, "loosened": [{"test": "[engine:junit-jupiter]/[class:T]/[method:b()]"}]}
    pom, declined = _whole("m", "unmappable-paths"), _whole("m", "daemon-refused")
    for why, explanations, records, expected in (
            ("startup coverage", [_whole("m", "startup-coverage")], _recorded(m="narrowed"), hr.FULL_RUN),
            ("every map widened or whole", [_whole("m"), _whole("n", "map-unusable")],
             _recorded(m="narrowed", n="full-run"), hr.FULL_RUN),
            ("no record of the widened map", [_whole("m")], None, hr.FULL_RUN),
            ("the other map did not answer", [_whole("m")], _recorded(m="narrowed", n="narrowed"),
             hr.MAP_UNANSWERED),
            ("no map widened, one did not answer", [narrow], _recorded(n="narrowed", m="narrowed"),
             hr.MAP_UNANSWERED),
            ("the other map narrowed", [_whole("m"), narrow], _recorded(m="narrowed", n="narrowed"),
             hr.PARTLY_WIDENED),
            ("loosened, and no record", [loose], _recorded(n=None), hr.NO_RECORD),
            ("nothing loosened, and no record", [narrow], _recorded(n=None), None),
            ("loosened under whole classes", [loose], {"n": {"notes": {
                "outcome": "narrowed", hr.GRANULARITY_NOTE: "true"}}}, hr.WHOLE_CLASSES),
            ("a POM edit the run accepts", [pom], _recorded(m="narrowed"), hr.EXPLAINED_OTHERWISE),
            ("a declined module", [declined, narrow], _recorded(m=None, n="narrowed"), None),
            ("a full run in both modes", [_whole("m")], _recorded(m="full-run"), None),
            ("nothing forced", [narrow], _recorded(n="narrowed"), None),
            ("not asked", None, _recorded(m="narrowed"), None)):
        got = hr.widening(explanations, records)
        if got != expected:
            failures += fail(f"{why}: {got}, expected {expected}")
    got = hr.measure(report(["T::a"]), report(SUITE, ["T::b"]), report(SUITE), lambda *_: False,
                     [pom], records=_recorded(m="narrowed"))
    if got["missed"] != ["T::b"] or got["optimistic"] != {
            "unanswered": True, "cause": "explained-otherwise", "cause_detail": None, "log": None}:
        failures += fail(f"an explanation that is not the mode's erased a miss: {got['optimistic']}")
    return failures


def case_a_loosened_test_that_runs_in_any_mode_is_not_taken_out():
    """The explanation asks the selector alone: not the filter, which keeps a pin, nor the test JVM,
    which may refuse to select at all."""
    failures = 0
    a, b = ("[engine:junit-jupiter]/[class:T]/[method:%s()]" % name for name in "ab")
    ask = [{"fullRun": False, "map": "m", "loosened": [{"test": a}, {"test": b}]}]
    for outcome, verdict, executions, missed in (
            ("narrowed", "SHARES_JVM_WITH_CHANGE", 2, ["T::b"]), ("narrowed", "ALWAYS_RUN", 3, []),
            ("narrowed", "DECLARES_CHANGED_PATH", 3, []), ("narrowed", "ENGINE_RUNS_EVERYTHING", 3, []),
            ("full-run", "FULL_RUN", 4, [])):
        records = _recorded(m=outcome)
        records["m"]["decided"] = [(a, "included/SHARES_JVM_WITH_CHANGE"), (b, f"included/{verdict}")]
        got = hr.measure(report(SUITE), report(SUITE, ["T::b"]), report(SUITE), lambda *_: False, ask,
                         records=records)["optimistic"]
        if (got["executions"], got["missed"]) != (executions, missed):
            failures += fail(f"{outcome}, b {verdict}: {got}")
    return failures


def case_a_loosened_test_is_found_whatever_control_characters_its_name_holds():
    """Surefire writes a raw tab, which an XML reader gives back as a space; Gradle writes it escaped."""
    failures = 0
    for held, written in (("\t", "\t"), ("\t", "&#9;"), ("\n", "&#10;"), ("\r\n", "&#13;&#10;"),
                          ("\r\n", "&#10;"), ("\r", "&#13;")):
        with tempfile.TemporaryDirectory() as root:
            path = os.path.join(root, "TEST-p.C.xml")
            with open(path, "w", encoding="utf-8", newline="") as handle:
                handle.write(f'<testsuite><testcase classname="p.C" name="t[a{written}b]"/></testsuite>')
            ran = hr.read_reports([path], 0)
        ask = [{"loosened": [{"test": f"[engine:junit-vintage]/[runner:p.C]/[test:t%5Ba{held}b%5D(p.C)]"}]}]
        gone, unclear = hr.loosened_keys(ask, ran)
        if len(ran.ran) != 1 or gone != ran.ran or unclear:
            failures += fail(f"{held!r} written {written!r}: {ran.ran}, loosened {gone}")
    return failures


def case_an_optimistic_explanation_names_its_map():
    failures = 0
    with tempfile.TemporaryDirectory() as root:
        dirs = [os.path.join(root, name) for name in ("m", "n", "silent")]
        for directory in dirs:
            os.makedirs(directory)
        for directory, whole in zip(dirs, (True, False)):
            with open(os.path.join(directory, "explain.json"), "w", encoding="utf-8") as handle:
                json.dump({"fullRun": whole}, handle)
        builds = object.__new__(hr.Builds)
        builds.map_dirs = lambda: dirs
        builds._ask = lambda *_: (hr.BUILD_FAILED, "log", 0)
        got = builds.explain("base")
    if got != [{"fullRun": True, "map": "m"}, {"fullRun": False, "map": "n"}]:
        failures += fail(f"each explanation with its map: {got}")
    return failures


def case_the_isolated_map_selects_and_records_beside_the_shared_one():
    failures = 0
    stubs = Stubs(full={"c1": (hr.OK, ["T::b"])}, selected={"c1": ["T::a", "T::b"]})
    seen = []

    def iso_select(base):
        seen.append(("iso-select", base))
        return hr.Arm(hr.OK, report(["T::a"]), 1.0)

    def iso_record():
        seen.append(("iso-record", stubs.at))
        return hr.Arm(hr.OK, report(SUITE), 1.0)

    _, rows = hr.walk(pairs("c1"), prepare=stubs.prepare, record=stubs.record, select=stubs.select,
                      rerun_alone=stubs.rerun_alone, budget_seconds=1e9, clock=Clock(),
                      isolated={"record": iso_record, "select": iso_select})
    if seen != [("iso-record", "p0"), ("iso-select", "staged-p0"), ("iso-record", "c1")]:
        failures += fail(f"the isolated map's runs: {seen}")
    if rows[0]["isolated"].get("missed") != ["T::b"] or rows[0]["missed"]:
        failures += fail(f"the isolated row: {rows[0]}")
    if hr.sums(rows)["isolated"]["measured"] != 1:
        failures += fail(f"the isolated sums: {hr.sums(rows)}")
    return failures


def case_shards_cover_every_commit_once_in_order():
    failures = 0
    window = pairs(*[f"c{i}" for i in range(11)])
    for count in (1, 3, 4, 11):
        joined = [p for i in range(1, count + 1) for p in hr.shard_of(window, i, count)]
        if joined != window:
            failures += fail(f"{count} shards do not cover the window once in order")
    try:
        hr.parse_shard("5/4")
        failures += fail("a shard past its count was accepted")
    except ValueError:
        pass
    return failures


def case_the_window_is_the_first_parent_commits_after_its_start():
    failures = 0
    root = os.path.join(tempfile.mkdtemp(prefix="history-window-"), "repo")
    TMP.append(os.path.dirname(root))
    repo = Repo(root)
    for name in ("a", "b"):
        repo.commit(name, {f"{name}.txt": name})
    repo.git("checkout", "-q", "-b", "side")
    repo.commit("s", {"s.txt": "s"})
    repo.git("checkout", "-q", "main")
    repo.commit("c", {"c.txt": "c"})
    repo.git("merge", "-q", "--no-ff", "-m", "merge", "side")
    merge = repo.git("rev-parse", "HEAD").strip()
    if hr.start_of(root, ["--from", repo.shas["a"], "--to", merge, "--shard", "1/2"]) \
            != repo.shas["a"] or hr.start_of(root, ["--to", merge, "--commits", "2"]) != repo.shas["b"]:
        failures += fail("the preflight's commit is not the parent of the window's first pair")
    got = hr.window(root, merge, repo.shas["a"])
    if [p["sha"] for p in got] != [repo.shas["b"], repo.shas["c"], merge]:
        failures += fail(f"the window is not the first-parent commits after its start: {got}")
    if got[-1]["parent"] != repo.shas["c"]:
        failures += fail("a merge's parent is not its first parent")
    if [p["sha"] for p in hr.window(root, merge, commits=2)] != [repo.shas["c"], merge]:
        failures += fail("the last N commits are not the newest first-parent ones")
    return failures


def case_the_plan_sizes_shards_and_the_merge_names_a_missing_one():
    failures = 0
    entries = hr.plan(["jsoup-history", "moshi"], "full", tip=lambda url: "tip")
    jsoup = [e for e in entries if e["project"] == "jsoup-history"]
    if len(jsoup) != 2 or "--from" not in jsoup[0]["args"]:
        failures += fail(f"jsoup-history's plan: {jsoup}")
    latest = hr.plan(["moshi", "jsoup-history"], "latest", tip=lambda url: f"tip-of-{url}")
    if latest[0]["args"][:4] != ["--to", "tip-of-https://github.com/square/moshi.git", "--commits",
                                 "20"]:
        failures += fail(f"the later releases' window: {latest}")
    capped = hr.plan(["iceberg"], "latest", tip=lambda url: "tip")
    if capped[0]["args"][:4] != ["--to", "tip", "--commits", "10"]:
        failures += fail(f"history_latest did not cap the window: {capped}")
    shenyu = hr.plan(["shenyu"], "full", tip=None)
    budget = int(shenyu[0]["args"][shenyu[0]["args"].index("--budget-minutes") + 1])
    per_shard = -(-200 // len(shenyu))
    if (per_shard + 1) * hr.PAIR_SECONDS["shenyu"] > budget * 60 + hr.PAIR_SECONDS["shenyu"]:
        failures += fail(f"shenyu's shards hold more pairs than their budget: {len(shenyu)} shards, "
                         f"{budget} minutes")
    if "--isolated" not in hr.plan(["grpc-java"], "full", {"grpc-java"}, tip=None)[0]["args"]:
        failures += fail("the isolated arm was not planned")
    directory = tempfile.mkdtemp(prefix="history-merge-")
    TMP.append(directory)
    planned = [{"project": "demo", "shard": i, "of": 3} for i in (1, 2, 3)]
    for index, rows in ((1, pairs("c1")), (3, pairs("c3"))):
        stubs = Stubs()
        _, walked = walk(stubs, rows)
        with open(os.path.join(directory, hr.shard_file("demo", index, 3)), "w") as handle:
            json.dump({"schema": hr.SCHEMA, "project": "demo", "plugin_commit": "abc",
                       "first": rows[0]["sha"], "last": rows[-1]["sha"], "rows": walked}, handle)
    merged = hr.merge(directory, planned)
    if merged["missing"] != ["demo shard 2 of 3"]:
        failures += fail(f"the missing shard was not named: {merged['missing']}")
    if merged["projects"]["demo"]["sums"]["drawn"] != 2:
        failures += fail("a missing shard counted as anything")
    if [(e["arm"], e["slice"], e["cause"]) for e in merged["not_measured"]] != \
            [("shared", "2/3", "shard-failed")]:
        failures += fail(f"the missing shard is not in not_measured: {merged['not_measured']}")
    if "- demo shared 2/3: `shard-failed`" not in hr.page(merged):
        failures += fail("the page does not name the missing shard")
    return failures


def case_a_set_run_walks_each_entry_alone_and_reports_per_kind():
    failures = 0
    directory = tempfile.mkdtemp(prefix="history-set-")
    TMP.append(directory)
    listed = os.path.join(directory, "history-set.toml")
    with open(listed, "w") as handle:
        handle.write(f'[[entry]]\nproject = "moshi"\ncommit = "{"6" * 40}"\n'
                     f'kind = "unclassified"\nwhy = "added"\nadded = "0.11"\n'
                     f'outside_draw = true\n')
        for project, commit, kind, retired in (("moshi", "1" * 40, "leaf-body", None),
                                               ("moshi", "2" * 40, "test-only", None),
                                               ("moshi", "3" * 40, "resource", "0.12: gone"),
                                               ("moshi", "5" * 40, "docs-only", None),
                                               ("shenyu", "4" * 40, "leaf-body", None)):
            handle.write(f'[[entry]]\nproject = "{project}"\ncommit = "{commit}"\n'
                         f'kind = "{kind}"\nwhy = "drawn"\nadded = "0.11"\n'
                         + (f'retired = "{retired}"\n' if retired else ""))
    entries = hr.plan(["moshi"], "set", {"moshi"}, set_path=listed, version="v" * 40)
    if entries[0].get("outside_draw") is not True or entries[0]["kind"] != "unclassified":
        failures += fail(f"the addition lost its mark: {entries[0]}")
    added, entries = entries[0], entries[1:]
    if [(e["shard"], e["kind"], e["args"][:4], "--isolated" in e["args"]) for e in entries] != [
            ("set-111111111111", "leaf-body", ["--from", "1" * 40 + "^1", "--to", "1" * 40], True),
            ("set-222222222222", "test-only", ["--from", "2" * 40 + "^1", "--to", "2" * 40], True),
            ("set-555555555555", "docs-only", ["--from", "5" * 40 + "^1", "--to", "5" * 40], True)]:
        failures += fail(f"the set's plan: {entries}")
    # Two entries of one project, not consecutive, merged without a continuity break.
    out = os.path.join(directory, "out")
    os.makedirs(out)
    entries.append(added)
    for entry, (status, failed) in zip(entries, ((hr.OK, ()), (hr.OK, ("T::a",)),
                                                 (hr.BUILD_FAILED, ()), (hr.OK, ("T::c",)))):
        rows = pairs(entry["commit"])
        _, walked = walk(Stubs(full={rows[0]["sha"]: (status, failed)},
                               selected={rows[0]["sha"]: ["T::b"]}), rows)
        with open(os.path.join(out, hr.shard_file("moshi", entry["shard"], 1)), "w") as handle:
            json.dump({"schema": hr.SCHEMA, "project": "moshi", "plugin_commit": "abc",
                       "first": rows[0]["sha"], "last": rows[-1]["sha"], "rows": walked}, handle)
    merged = hr.merge(out, entries)
    if merged["missing"] or merged.get("set") != {
            "versions": ["v" * 40], "planned": {"leaf-body": 1, "test-only": 1, "docs-only": 1,
                                                hr.OUTSIDE_DRAW: 1}}:
        failures += fail(f"the set's merge: {merged['missing']}, {merged.get('set')}")
    if [r["kind"] for r in merged["projects"]["moshi"]["rows"]] != \
            ["leaf-body", "test-only", "docs-only", "unclassified"]:
        failures += fail(f"rows lost their kind: {merged['projects']['moshi']['rows']}")
    if merged["projects"]["moshi"]["blastradius"] is not None:
        failures += fail("a set run printed a published window beside the set")
    wrong = hr.merge(out, [dict(e, commit="9" * 40) if e["kind"] == "leaf-body" else e
                           for e in entries])
    if not any("not 999999999999 alone" in m for m in wrong["missing"]):
        failures += fail(f"a shard that walked another commit was not named: {wrong['missing']}")
    page = hr.page(merged)
    for line in ("Over `bench/history-set.toml`, blob vvvvvvvvvvvv",
                 "| leaf-body | 1 | 1 | 1 / 4 | 75.0% | not measurable (none at risk) |",
                 "| test-only | 1 | 1 | 1 / 4 | 75.0% | 1 of 1 |",
                 "| kotlin-move | none measured (no entry in this run) | - | - | - | - |",
                 "| docs-only | none measured (1 does-not-build) | - | - | - | - |",
                 "| total | 2 of 3 (1 does-not-build) | 2 | 2 / 8 | 75.0% | 1 of 1 |",
                 "| added outside the draw | 1 | 1 | 1 / 4 | 75.0% | 1 of 1 |"):
        if line not in page:
            failures += fail(f"the page lacks {line!r}:\n{page}")
    if page.index("per kind of change") > page.index("consecutive real commits"):
        failures += fail("the table per kind does not come first")
    try:
        hr.plan(["moshi"], "set", set_path=os.path.join(directory, "absent.toml"))
        failures += fail("a set run without a list was planned")
    except SystemExit as error:
        if "no history set yet" not in str(error):
            failures += fail(f"a set run without a list: {error}")
    return failures


def case_a_poms_own_arg_line_is_staged_to_carry_the_agents():
    failures = 0
    root = tempfile.mkdtemp(prefix="history-argline-")
    TMP.append(root)
    os.makedirs(os.path.join(root, "m"))
    for path, text in (("pom.xml", "<argLine>-Xss640k</argLine>"),
                       ("m/pom.xml", "<argLine>@{argLine} -Xmx1g</argLine>")):
        with open(os.path.join(root, path), "w", encoding="utf-8") as handle:
            handle.write(text)
    hr.prepend_argline(root)
    got = [open(os.path.join(root, p), encoding="utf-8").read() for p in ("pom.xml", "m/pom.xml")]
    if got != ["<argLine>@{argLine} -Xss640k</argLine>", "<argLine>@{argLine} -Xmx1g</argLine>"]:
        failures += fail(f"the staged argLines: {got}")
    return failures


def case_a_root_module_report_reruns_without_a_module():
    failures = 0
    builds = hr.Builds.__new__(hr.Builds)
    builds.reactor, builds.checkout, builds.module = True, "/c", ""
    got = [builds._module_of(p) for p in ("/c/target/surefire-reports/TEST-a.xml",
                                          "/c/m/n/target/surefire-reports/TEST-b.xml")]
    if got != ["", "m/n"]:
        failures += fail(f"the modules of root and nested reports: {got}")
    return failures


def case_the_reactor_explain_asks_in_the_environment_of_the_map():
    builds = hr.Builds.__new__(hr.Builds)
    builds.reactor, builds.maven, builds.counter, builds.logs = True, True, 0, "/logs"
    builds.run = type("Run", (), {"MAVEN_PLUGIN_VERSION": "1"})
    builds.map_dirs = lambda: []
    calls = []
    builds._maven = lambda arguments, log, select=False: calls.append(arguments) or (hr.OK, 1.0)
    builds.explain("base")
    if not calls or "-Dmaven.test.failure.ignore=true" not in calls[0]:
        return fail(f"the reactor explain command: {calls}")
    return 0


# Engine ids as the map, the query and the decision record name a test.
A, B, C, D = (f"[engine:junit-jupiter]/[class:p.T]/[method:{m}()]" for m in "abcd")
NESTED = "[engine:junit-platform-suite]/[suite:p.S]/[engine:junit-jupiter]/[class:p.T]"


def answer(tests=(), run="selected", complete=False, **also):
    """A `query.json` listing `tests`, its `alsoRuns` from `also`."""
    found = {"run": run, "complete": complete, "incompleteReasons": also.pop("reasons", []),
             "alsoRuns": {"notInMapClasses": [], "changedTestClasses": [], "alwaysRunPatterns": [],
                          "tags": [], "tagScanIncomplete": None, "scopedDependsOn": [], **also}}
    if run == "selected":
        found["tests"] = [{"id": test} for test in tests]
    return found


def record(outcome="narrowed", **included):
    """A decision record including each test of `included` (test: reason), excluding `D`."""
    decided = [(test, f"included/{reason}") for test, reason in included.items()]
    return {"notes": {"outcome": outcome}, "included": list(included),
            "decided": decided + [(D, "excluded/SKIPPED")], "verdicts": Counter(), "rules": None}


def case_a_query_answer_is_compared_with_what_its_selecting_run_included():
    """Each row of the comparison table, on literal inputs."""
    failures = 0
    reach = {A: "REACHES_CHANGE", B: "REACHES_CHANGE"}
    cases = [
        ("the same tests", answer([A, B]), record(**reach), False, {}),
        ("everything against a narrowed run", answer(run="everything"), record(**reach), False,
         {"full-run": {"run": "narrowed"}}),
        ("a list against a decline", answer([A]), None, True, {"full-run": {"run": "declined"}}),
        ("a list against a full run", answer([A]), record("full-run", **reach), False,
         {"full-run": {"run": "full-run"}}),
        ("everything against a decline", answer(run="everything"), None, True, {}),
        ("everything against a full run", answer(run="everything"), record("full-run"), False, {}),
        ("a new test announced by its class", answer([A], notInMapClasses=["p.T"]),
         record(**{A: "REACHES_CHANGE", C: "NOT_IN_MAP"}), False, {}),
        ("a new test in a changed test class", answer([A], changedTestClasses=["p.T"]),
         record(**{A: "REACHES_CHANGE", C: "NOT_IN_MAP"}), False, {}),
        ("a new test whose class the answer does not name", answer([A], notInMapClasses=["p.N"]),
         record(**{A: "REACHES_CHANGE", C: "NOT_IN_MAP"}), False,
         {"unannounced": {"count": 1, "tests": [C]}}),
        ("a pinned test announced by pattern", answer([A], alwaysRunPatterns=["*T"]),
         record(**{A: "REACHES_CHANGE", C: "ALWAYS_RUN"}), False, {}),
        ("a pinned test announced by tag", answer([A], tags=["slow"]),
         record(**{A: "REACHES_CHANGE", C: "ALWAYS_RUN"}), False, {}),
        ("a declared dependency announced by tag", answer([A], tags=["dependsOn:x"]),
         record(**{A: "REACHES_CHANGE", C: "DECLARES_CHANGED_PATH"}), False, {}),
        ("a declared dependency announced by its entry", answer([A], scopedDependsOn=["glob{x}"]),
         record(**{A: "REACHES_CHANGE", C: "DECLARES_CHANGED_PATH"}), False, {}),
        ("a whole-class runner announced", answer([A], reasons=[
            "the task does not run on the JUnit Platform, so its runner decides whole classes "
            "when the tests run"]),
         record(**{A: "REACHES_CHANGE", C: "CLASS_RUNS_WHOLE"}), False, {}),
        ("a class template a suite hides the tests of", answer([A], complete=True),
         record(**{A: "REACHES_CHANGE", f"{NESTED}/[nested-class-template:N]": "CLASS_RUNS_WHOLE",
                   f"{NESTED}/[fq-nested-class-template:p.Base$N]": "CLASS_RUNS_WHOLE",
                   f"{NESTED}/[class-template:p.U]": "CLASS_RUNS_WHOLE"}), False, {}),
        ("a new test of an inherited nested class", answer([A], notInMapClasses=["p.T$N"]),
         record(**{A: "REACHES_CHANGE",
                   "[engine:junit-jupiter]/[class:p.T]/[fq-nested-class:p.Base$N]/[method:m()]": "NOT_IN_MAP"}),
         False, {}),
        ("a class template included for a reason the answer should give", answer([A]),
         record(**{A: "REACHES_CHANGE", f"{NESTED}/[nested-class-template:N]": "ALWAYS_RUN"}), False,
         {"unannounced": {"count": 1, "tests": [f"{NESTED}/[nested-class-template:N]"]}}),
        ("a test run whole below a class template", answer([A]),
         record(**{A: "REACHES_CHANGE",
                   f"{NESTED}/[nested-class-template:N]/[method:m()]": "CLASS_RUNS_WHOLE"}), False,
         {"unannounced": {"count": 1, "tests": [f"{NESTED}/[nested-class-template:N]/[method:m()]"]}}),
        ("the engine's own row", answer([A]),
         record(**{A: "REACHES_CHANGE", "[engine:junit-jupiter]": "SELECTION_NOT_REQUESTED"}),
         False, {}),
        ("a pinned test unannounced", answer([A]),
         record(**{A: "REACHES_CHANGE", C: "ALWAYS_RUN"}), False,
         {"unannounced": {"count": 1, "tests": [C]}}),
        ("a tagged test behind an unfinished scan", answer([A], tagScanIncomplete="timeout"),
         record(**{A: "REACHES_CHANGE", C: "ALWAYS_RUN"}), False,
         {"unannounced-tagged": {"count": 1, "tests": [C]}}),
        ("a new test behind a complete answer", answer([A], complete=True),
         record(**{A: "REACHES_CHANGE", C: "NOT_IN_MAP"}), False,
         {"unannounced": {"count": 1, "tests": [C]},
          "incomplete-unsaid": {"count": 1, "tests": [C]}}),
        ("a listed test the run left out", answer([A, D]), record(**{A: "REACHES_CHANGE"}), False,
         {"not-run": {"count": 1, "tests": [D]}}),
        ("class rounding announced", answer([A], reasons=[
            "selection is rounded up to whole classes when the tests run"]),
         record(**{A: "REACHES_CHANGE", C: "CLASS_GRANULARITY"}), False, {}),
        ("a TestNG dependency announced", answer([A], reasons=[
            "the TestNG tests a listed one depends on (dependsOnMethods, dependsOnGroups) run too"]),
         record(**{A: "REACHES_CHANGE", C: "DEPENDED_ON"}), False, {}),
        ("a TestNG dependency unannounced", answer([A], reasons=[
            "selection is rounded up to whole classes when the tests run"]),
         record(**{A: "REACHES_CHANGE", C: "DEPENDED_ON"}), False,
         {"unannounced": {"count": 1, "tests": [C]}}),
        ("a test the rules reach yet the answer left out", answer([A]),
         record(**{A: "REACHES_CHANGE", C: "SHARES_JVM_WITH_CHANGE"}), False,
         {"unannounced": {"count": 1, "tests": [C]}}),
    ]
    for label, given, run, declined, wanted in cases:
        got = hr.compare_query(given, run, declined)
        if got.get("kinds") != wanted:
            failures += fail(f"{label}: {got}")
    many = {f"[engine:junit-jupiter]/[class:p.T]/[method:m{i:02d}()]": "ALWAYS_RUN"
            for i in range(25)}
    got = hr.compare_query(answer([]), record(**many), False)["kinds"]["unannounced"]
    if got["count"] != 25 or len(got["tests"]) != hr.QUERY_IDS:
        failures += fail(f"25 unannounced tests: {got}")
    if hr.compare_query(answer([A]), None) != {"answer": "selected",
                                               "not_compared": "no-decision-record"}:
        failures += fail("a map with no record and no decline was compared")
    if hr.compare_query(None, record(**reach)) != {"answer": "unanswered"}:
        failures += fail("a map with no answer was compared")
    got = hr.compare_query(answer([A, B, D]), {**record(**{A: "REACHES_CHANGE"}),
                                               "decided": [(A, "included/REACHES_CHANGE")]})
    if got != {"answer": "selected", "kinds": {}, "not_discovered": 2}:
        failures += fail(f"listed tests the run never discovered: {got}")
    for outcome in (None, "not-decided"):
        got = hr.compare_query(answer([A]), record(outcome, **reach))
        if got != {"answer": "selected", "not_compared": "outcome-unknown"}:
            failures += fail(f"a record whose outcome is {outcome}: {got}")
    return failures


def case_a_map_without_a_record_is_declined_only_by_its_own_decline():
    failures = 0
    listed = {"answers": {"m1": answer([A]), "m2": answer([A])}}
    for label, asked, declines, wanted in (
            ("one map, its task declined", {"answers": {"m1": answer([A])}},
             {":core:test": "jvm-version"}, {"m1"}),
            ("a reactor, one module declined", listed, {"a surefire (default-test)": "x"}, set()),
            ("a reactor, the whole build declined", listed, {"*": "maven-version"}, {"m1", "m2"})):
        got = hr.compare_queries(asked, {}, declines)["maps"]
        declined = {name for name, entry in got.items()
                    if entry.get("kinds") == {"full-run": {"run": "declined"}}}
        if declined != wanted or any(e.get("not_compared") != "no-decision-record"
                                     for n, e in got.items() if n not in wanted):
            failures += fail(f"{label}: {got}")
    return failures


def case_a_walk_asks_the_query_before_each_selecting_run_and_compares_it():
    failures = 0
    name = "core-test-1"
    stubs = Stubs(full={"c2": (hr.BUILD_FAILED, ())}, explain={"c1": [{"loosened": []}]},
                  query={"c1": {"answers": {name: answer([A])}},
                         "c3": {"cause": "query-failed", "cause_detail": "boom", "log": "q.log"}},
                  records={"c1": {name: record(**{A: "REACHES_CHANGE"})},
                           "c3": {name: record(**{A: "REACHES_CHANGE"})}})
    _, rows = walk(stubs, pairs("c1", "c2", "c3", "c4"), explain=True, query=True)
    asks = [c for c in stubs.calls if c[0] in ("explain", "query", "select")]
    if asks[:3] != [("explain", "c1", "staged-p0"), ("query", "c1", "staged-p0"),
                    ("select", "c1", "staged-p0")]:
        failures += fail(f"the asks at c1: {asks}")
    # c2 does not build, so c3's parent is no map: it records and asks nothing.
    if [c[1] for c in asks if c[0] == "query"] != ["c1", "c2", "c4"]:
        failures += fail(f"the commits the query was asked at: {asks}")
    if rows[0]["query"] != {"maps": {name: {"answer": "selected", "kinds": {}}}}:
        failures += fail(f"an agreeing row: {rows[0].get('query')}")
    if "query" in rows[1] or "query" in rows[2]:
        failures += fail(f"an excluded row carries a query: {rows[1:3]}")
    if rows[3]["query"] != {"maps": {}, "cause": "no-answer", "cause_detail": None, "log": None}:
        failures += fail(f"a row whose ask returned nothing: {rows[3].get('query')}")
    stubs = Stubs(query={"c1": {"cause": "query-failed", "cause_detail": "boom", "log": "q.log"}},
                  records={"c1": {name: record(**{A: "REACHES_CHANGE"})}})
    _, rows = walk(stubs, pairs("c1"), query=True)
    if rows[0]["query"] != {"maps": {name: {"answer": "unanswered"}}, "cause": "query-failed",
                            "cause_detail": "boom", "log": "q.log"}:
        failures += fail(f"an unanswered ask's row: {rows[0]['query']}")
    _, rows = walk(Stubs(), pairs("c1", "c2"))
    if any("query" in row for row in rows) or "query" in hr.sums(rows):
        failures += fail(f"a walk without the ask wrote a query: {rows}")
    stubs = Stubs(query={})
    _, rows = walk(stubs, pairs("c1", "c2"), budget=0, query=True)
    if any(c[0] == "query" for c in stubs.calls) or \
            [row.get("reason") for row in rows] != ["budget", "budget"]:
        failures += fail(f"a walk out of budget asked the query: {stubs.calls}")
    return failures


def case_the_query_sums_and_page_count_each_pair_once():
    failures = 0
    measured = {"outcome": hr.MEASURED, "selected_executions": 1, "full_executions": 2,
                "at_risk": [], "missed": [], "flaky": [], "failing_both": 0}
    agree = {"answer": "selected", "kinds": {}}
    full = {"answer": "everything", "kinds": {"full-run": {"run": "narrowed"}}}
    gone = {"answer": "selected", "kinds": {"not-run": {"count": 2, "tests": [A, B]}}}
    rows = [{"sha": "c1" * 6, "parent": "c0", **measured,
             "query": {"maps": {"m": agree, "n": gone}}},
            {"sha": "c2" * 6, "parent": "c1", **measured, "query": {"maps": {"m": full}}},
            {"sha": "c3" * 6, "parent": "c2", **measured,
             "query": {"maps": {"m": {"answer": "unanswered"}}, "cause": "query-failed",
                       "cause_detail": "boom", "log": "q.log"}}]
    got = hr.sums(rows)["query"]
    wanted = {"pairs": 4, "compared": 3, "agreeing": 1, "kinds": {"full-run": 1, "not-run": 1},
              "unanswered": 1, "not_compared": 0, "asks_unanswered": {"query-failed": 1}}
    if got != wanted:
        failures += fail(f"the query sums: {got}")
    merged = {"projects": {"demo": {"sums": hr.sums(rows), "first": "c1", "last": "c3",
                                    "rows": rows}}, "missing": [], "caveats": []}
    text = hr.page(merged)
    if "### Query against the run" not in text \
            or "| demo | 4 | 1 of 3 | 1 | 0 | 0 | 0 | 1 | 1, 1 `query-failed` | 0 |" not in text \
            or "- demo c2c2c2c2c2c2 `m`: `full-run` narrowed" not in text \
            or "- demo c1c1c1c1c1c1 `n`: `not-run` 2" not in text:
        failures += fail(f"the page's query table:\n{text}")
    for row in rows:
        del row["query"]
    if "Query against the run" in hr.page({**merged, "projects": {"demo": {
            **merged["projects"]["demo"], "sums": hr.sums(rows)}}}):
        failures += fail("a file written before the query ask shows its table")
    return failures


def case_the_query_ask_reads_each_maps_fresh_answer_or_says_why():
    failures = 0
    if (hr.query_task(":core:test"), hr.query_task("jvmTest")) != \
            (":core:yoriwakeQueryTest", "yoriwakeQueryJvmTest"):
        failures += fail("the test task's query name")
    directory = tempfile.mkdtemp(prefix="history-query-")
    TMP.append(directory)
    maps = [os.path.join(directory, name) for name in ("m1", "m2")]
    for path in maps:
        os.makedirs(path)
    builds = hr.Builds.__new__(hr.Builds)
    builds.reactor, builds.maven, builds.counter, builds.logs = False, False, 0, directory
    builds.checkout, builds.project, builds.task = directory, {}, ":core:test"
    builds.map_dirs = lambda: maps
    calls = []
    for code, written, wanted in ((0, True, None), (1, False, "query-failed"),
                                  (0, False, "no-answer")):
        def gradle(checkout, project, args, log_path, code=code, written=written):
            calls.append(args)
            with open(log_path, "w") as handle:
                handle.write(GRADLE_REFUSAL if code else "")
            if written:
                path = os.path.join(maps[0], "query.json")
                with open(path, "w") as handle:
                    json.dump(answer([A]), handle)
                # As after the second the ask took: a file written at once can read as older than the
                # ask, since Linux dates files by a clock some milliseconds behind.
                os.utime(path, (time.time() + 1,) * 2)
            return code, 1.0
        builds.run = type("Run", (), {"INIT_SCRIPT_ARGS": [], "TIMING_ARM_FLAGS": [],
                                      "gradle": staticmethod(gradle)})
        if not written:
            # The earlier ask's answer, which this ask must not read as its own.
            os.utime(os.path.join(maps[0], "query.json"), (0, 0))
        got = builds.query("base")
        if wanted is None and got != {"answers": {"m1": answer([A])}}:
            failures += fail(f"a fresh answer: {got}")
        if wanted is not None and (got.get("cause") != wanted
                                   or not str(got.get("log")).endswith("-query.log")):
            failures += fail(f"an ask that answered nothing (exit {code}): {got}")
    if calls[0] != [":core:yoriwakeQueryTest", "-Pyoriwake.base=base"]:
        failures += fail(f"the Gradle query command: {calls[0]}")
    module, calls = _module_builds({"name": "camel", "build": "maven", "module": "core/camel-util"})
    module.query("base")
    if calls[0][:4] != ["-pl", "core/camel-util", "-am", "test-compile"] \
            or not calls[0][4].endswith(":query") or "-Dyoriwake.base=base" not in calls[0] \
            or any("mode" in argument for argument in calls[0]):
        failures += fail(f"the module walk's query: {calls}")
    return failures


GRADLE_REFUSAL = """FAILURE: Build failed with an exception.

* Where:
Settings file '/c/grails-gradle/settings.gradle' line: 33

* What went wrong:
An exception occurred applying plugin request [id: 'com.gradle.develocity']
> Failed to apply plugin class 'Develocity'.
   > [yoriwake] yoriwake.mode=optimistic is set outside the command line

* Try:
> Run with --stacktrace option to get the stack trace.
"""


def case_an_optimistic_ask_that_answered_nothing_says_why():
    failures = 0
    directory = tempfile.mkdtemp(prefix="history-explain-")
    TMP.append(directory)
    log = os.path.join(directory, "0002-explain-optimistic.log")
    with open(log, "w") as handle:
        handle.write(GRADLE_REFUSAL)
    if hr.failure_line(log) != "[yoriwake] yoriwake.mode=optimistic is set outside the command line":
        failures += fail(f"Gradle's innermost cause: {hr.failure_line(log)!r}")
    with open(log, "w") as handle:
        handle.write("[INFO] Scanning\n[ERROR] Failed to execute goal x: boom\n[ERROR] \n")
    if hr.failure_line(log) != "Failed to execute goal x: boom":
        failures += fail(f"Maven's first error: {hr.failure_line(log)!r}")
    builds = hr.Builds.__new__(hr.Builds)
    builds.reactor, builds.maven, builds.counter, builds.logs = False, False, 0, directory
    builds.checkout, builds.project, builds.task = directory, {}, ":core:test"
    builds.map_dirs = lambda: []
    for code, text, wanted in ((1, GRADLE_REFUSAL, "explain-failed"), (0, "", "no-explanation")):
        def gradle(checkout, project, args, log_path, code=code, text=text):
            with open(log_path, "w") as handle:
                handle.write(text)
            return code, 1.0
        builds.run = type("Run", (), {"INIT_SCRIPT_ARGS": [], "TIMING_ARM_FLAGS": [],
                                      "gradle": staticmethod(gradle)})
        got = builds.explain("base")
        if not isinstance(got, dict) or got.get("cause") != wanted \
                or not str(got.get("log")).endswith("-explain-optimistic.log"):
            failures += fail(f"an unanswered ask (exit {code}): {got}")
    why = {"cause": "explain-failed", "cause_detail": "refused", "log": "0002-explain.log"}
    stubs = Stubs(explain={"c1": why, "c2": [{"loosened": []}]})
    _, rows = walk(stubs, pairs("c1", "c2"), explain=True)
    if rows[0]["optimistic"] != {"unanswered": True, **why}:
        failures += fail(f"the row of an unanswered ask: {rows[0]['optimistic']}")
    sums = hr.sums(rows)["optimistic"]
    if (sums["asked"], sums["answered"], sums["unanswered"]) != (2, 1, {"explain-failed": 1}):
        failures += fail(f"the optimistic sums: {sums}")
    page = hr.page({"projects": {"demo": {"sums": hr.sums(rows), "first": "c1", "last": "c2",
                                          "rows": rows}}, "missing": [], "caveats": []})
    if "| answered 1 of 2, 1 `explain-failed` |" not in page:
        failures += fail(f"the page's optimistic line:\n{page}")
    stubs = Stubs(explain={"c1": why, "c2": None})
    _, rows = walk(stubs, pairs("c1", "c2"), explain=True)
    _shard(directory, "demo", rows)
    merged = hr.merge(directory, [{"project": "demo", "shard": 1, "of": 1}])
    if [(e["arm"], e["cause"]) for e in merged["not_measured"]] != \
            [("optimistic", "explain-failed")]:
        failures += fail(f"an optimistic arm that answered nothing: {merged['not_measured']}")
    old = {"projects": {"demo": {"sums": {**hr.sums(rows), "optimistic": {
        "answered": 0, "executions": 0, "full_executions": 0, "missed": 0, "at_risk": 0}},
        "first": "c1", "last": "c2", "rows": rows}}, "missing": [], "caveats": []}
    if "| demo | optimistic (a decision) | 0 |" not in hr.page(old):
        failures += fail(f"an old file's optimistic line:\n{hr.page(old)}")
    return failures


def case_a_gradle_run_that_only_failed_tests_is_measured():
    failures = 0
    directory = tempfile.mkdtemp(prefix="history-gradle-")
    TMP.append(directory)
    logs = {"tests": "* What went wrong:\nExecution failed for task ':m:test'.\n> There were "
                     "failing tests.\n\n* Try:\n",
            "both": "* What went wrong:\nCompilation failed.\n\n* What went wrong:\n> There "
                    "were failing tests.\n\n* Try:\n",
            "none": "BUILD FAILED\n"}
    want = {"tests": hr.OK, "both": hr.BUILD_FAILED, "none": hr.BUILD_FAILED}
    for name, text in logs.items():
        path = os.path.join(directory, name)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(text)
        if hr._gradle_status(1, path) != want[name]:
            failures += fail(f"a {name} log read as {hr._gradle_status(1, path)}")
    if hr._gradle_status(0, "") != hr.OK or hr._gradle_status(hr.STALLED, "") != hr.TIMED_OUT:
        failures += fail("exit codes 0 and stalled are not ok and timed-out")
    return failures


def case_a_selecting_run_that_fails_to_build_is_select_failed():
    failures = 0

    class Broken(Stubs):
        def select(self, base):
            super().select(base)
            return hr.Arm(hr.BUILD_FAILED, report([]), 1.0)

    _, rows = walk(Broken(), pairs("c1", "c2"))
    if [row.get("reason") for row in rows] != ["select-failed", "select-failed"]:
        failures += fail(f"a selecting run that failed to build: {rows}")
    return failures


def case_the_shared_row_lists_only_the_flaky_tests_it_missed():
    failures = 0
    loosened = {"loosened": [{"test": "[engine:junit-jupiter]/[class:T]/[method:b()]"}]}
    stubs = Stubs(full={"c1": (hr.OK, ["T::b", "T::c"])}, selected={"c1": ["T::a", "T::b"]},
                  flaky=["T::b", "T::c"], explain={"c1": [loosened]})
    _, rows = walk(stubs, pairs("c1"), explain=True)
    if rows[0]["flaky"] != ["T::c"] or rows[0]["optimistic"]["flaky"] != ["T::b"]:
        failures += fail(f"the flaky tests: {rows[0]['flaky']}, {rows[0]['optimistic']}")
    return failures


def case_progress_files_the_unwalked_pairs_as_budget():
    failures = 0
    seen = []
    window = pairs("c1", "c2", "c3")
    hr.walk(window, prepare=Stubs().prepare, record=Stubs().record, select=Stubs().select,
            rerun_alone=lambda t, m: False, budget_seconds=1e9, clock=Clock(),
            progress=lambda initial, rows: seen.append(hr.sums(hr.with_unwalked(window, rows))))
    if [(s["measured"], s["excluded"].get("budget", 0), s["sums"]) for s in seen] != \
            [(0, 3, True), (1, 2, True), (2, 1, True), (3, 0, True)]:
        failures += fail(f"the partial files' sums: {seen}")
    return failures


def case_the_merge_names_shards_that_walked_different_windows():
    failures = 0
    directory = tempfile.mkdtemp(prefix="history-chain-")
    TMP.append(directory)
    for index, rows in ((1, pairs("c1")), (2, [{"sha": "x2", "parent": "x1"}])):
        _, walked = walk(Stubs(), rows)
        with open(os.path.join(directory, hr.shard_file("demo", index, 2)), "w") as handle:
            json.dump({"schema": hr.SCHEMA, "project": "demo", "rows": walked}, handle)
    merged = hr.merge(directory, [{"project": "demo", "shard": i, "of": 2} for i in (1, 2)])
    if not any("does not follow" in entry for entry in merged["missing"]):
        failures += fail(f"a break between shards was not named: {merged['missing']}")
    return failures


def case_a_project_that_measured_no_commit_is_named():
    directory = tempfile.mkdtemp(prefix="history-excluded-")
    TMP.append(directory)
    rows = [{"sha": f"c{i}", "parent": f"c{i - 1}", "outcome": hr.EXCLUDED, "reason": "does-not-build"}
            for i in (1, 2)]
    with open(os.path.join(directory, hr.shard_file("demo", 1, 1)), "w") as handle:
        json.dump({"schema": hr.SCHEMA, "project": "demo", "rows": rows}, handle)
    merged = hr.merge(directory, [{"project": "demo", "shard": 1, "of": 1}])
    if merged["missing"] != ["demo: none of its 2 commits measured"] \
            or "- demo shared: `does-not-build`: none of its 2 commits measured" \
            not in hr.page(merged):
        return fail(f"an all-excluded project was not named: {merged['missing']}")
    return 0


def _shard(directory, name, rows, index=1, of=1, **fields):
    with open(os.path.join(directory, hr.shard_file(name, index, of)), "w") as handle:
        json.dump({"schema": hr.SCHEMA, "project": name, "of": of, "rows": rows, **fields}, handle)


def case_an_isolated_walk_that_measured_no_pair_is_named_with_its_cause():
    failures = 0
    directory = tempfile.mkdtemp(prefix="history-isolated-")
    TMP.append(directory)
    measured = {"outcome": hr.MEASURED, "selected_executions": 1, "full_executions": 2,
                "at_risk": [], "missed": [], "flaky": [], "failing_both": 0}
    _shard(directory, "iso", [{"sha": "c1", "parent": "c0", **measured,
                               "isolated": {"select_status": hr.BUILD_FAILED, "recorded": True}},
                              {"sha": "c2", "parent": "c1", **measured,
                               "isolated": {"select_status": hr.BUILD_FAILED, "recorded": False}},
                              {"sha": "c3", "parent": "c2", **measured,
                               "isolated": {"recorded": False}}], isolated=True)
    _shard(directory, "fine", [{"sha": "c1", "parent": "c0", **measured,
                                "isolated": {**measured, "recorded": True}}], isolated=True)
    _shard(directory, "plain", [{"sha": "c1", "parent": "c0", **measured}])
    planned = [{"project": n, "shard": 1, "of": 1} for n in ("iso", "fine", "plain")]
    merged = hr.merge(directory, planned)
    got = [(e["project"], e["arm"], e["cause"]) for e in merged["not_measured"]]
    if got != [("iso", "isolated", "select-build-failed")]:
        failures += fail(f"the isolated walk's entries: {merged['not_measured']}")
    if hr.main(["merge", directory, "--plan", json.dumps(planned),
                "--out", os.path.join(directory, "out", "history.json")]) != 1:
        failures += fail("a not-measured isolated walk did not fail the merge")
    planned = planned[1:]
    if hr.main(["merge", directory, "--plan", json.dumps(planned),
                "--out", os.path.join(directory, "out", "history.json")]) != 0:
        failures += fail("a merge with every arm measured failed")
    return failures


def case_a_selecting_run_found_up_to_date_is_excluded_and_named():
    failures = 0
    stubs = Stubs()
    select = stubs.select

    def up_to_date(base):
        arm = select(base)
        arm.up_to_date = stubs.at == "c2"
        return arm

    stubs.select = up_to_date
    _, rows = walk(stubs, pairs("c1", "c2"))
    if [(r["outcome"], r.get("reason")) for r in rows] != [(hr.MEASURED, None),
                                                           (hr.EXCLUDED, "up-to-date")]:
        failures += fail(f"an UP-TO-DATE selecting run was measured: {rows}")
    if not hr.sums(rows)["sums"]:
        failures += fail("the up-to-date exclusion broke the sums")
    directory = tempfile.mkdtemp(prefix="history-up-to-date-")
    TMP.append(directory)
    _shard(directory, "demo", rows, index=2, of=2)
    _shard(directory, "demo", [], index=1, of=2)
    merged = hr.merge(directory, [{"project": "demo", "shard": i, "of": 2} for i in (1, 2)])
    if [(e["arm"], e["slice"], e["cause"]) for e in merged["not_measured"]] != \
            [("shared", "2/2", "up-to-date")]:
        failures += fail(f"the up-to-date row is not named: {merged['not_measured']}")
    log = os.path.join(directory, "select.log")
    with open(log, "w") as handle:
        handle.write("> Task :core:compileJava UP-TO-DATE\n> Task :core:test UP-TO-DATE\n")
    if not hr._task_up_to_date(log, ":core:test") or hr._task_up_to_date(log, ":other:test"):
        failures += fail("the log's UP-TO-DATE test task was not read")
    with open(log, "w") as handle:
        handle.write("> Task :test UP-TO-DATE\n")
    if not hr._task_up_to_date(log, "test"):
        failures += fail("a root build's UP-TO-DATE test task was not read")
    return failures


def case_an_old_history_file_without_not_measured_still_renders():
    old = {"projects": {}, "missing": ["demo shard 1 of 2"], "caveats": []}
    if "Missing, so not the planned run: demo shard 1 of 2." not in hr.page(old):
        return fail(f"an old file's missing shard is not on the page:\n{hr.page(old)}")
    return 0


def _record(outcome="narrowed", included=(), excluded=(), **notes):
    decided = ([(t, "included/COVERS_CHANGE") for t in included]
               + [(t, "excluded/NO_EDGE") for t in excluded])
    return {"notes": {"outcome": outcome, **notes}, "included": list(included),
            "decided": decided, "rules": None,
            "verdicts": Counter(verdict for _, verdict in decided)}


def case_every_measured_pair_names_why_it_did_not_narrow():
    failures = 0
    records = {"c1": {"map": _record(included=SUITE)},
               "c2": {},
               "c3": {"a": _record("full-run", included=SUITE, **{"full-run-kind": "setup"}),
                      "b": _record(included=["T::a"], excluded=["T::b"])}}
    stubs = Stubs()
    plain = stubs.select

    def select(base):
        arm = plain(base)
        arm.records = records[stubs.at]
        return arm
    stubs.select = select
    _, rows = walk(stubs, pairs("c1", "c2", "c3"))
    got = [(row.get("cause"), row.get("cause_detail")) for row in rows]
    wanted = [("wide:COVERS_CHANGE", "4 of 4"), ("no-record", None), ("forced:setup", None)]
    if got != wanted:
        failures += fail(f"the pairs' causes were {got}, wanted {wanted}")
    if sorted(rows[2].get("causes") or {}) != ["a", "b"] or "causes" in rows[0]:
        failures += fail(f"the reactor's per-map causes: {rows[2].get('causes')}")
    if rows[2].get("forced") is not None:
        failures += fail("a stub's detail was read as forced")
    if hr.forced(records["c3"]) != {"a": {"outcome": "full-run", "kind": "setup", "reason": None}}:
        failures += fail(f"forced from the records: {hr.forced(records['c3'])}")
    old = {key: value for key, value in rows[0].items() if key not in ("cause", "cause_detail")}
    page = hr.page({"projects": {"demo": {"sums": hr.sums(rows + [old]), "first": "c1",
                                          "last": "c9", "rows": rows + [old]}},
                    "missing": [], "caveats": []})
    for line in ("| demo | `forced:setup` | 1 |", "| demo | `unrecorded` | 1 |",
                 "| demo | `no-record` | 1 |"):
        if line not in page:
            failures += fail(f"the page lacks {line!r}:\n{page}")
    return failures


SHENYU_SELECT_LOG = """[INFO] Scanning for projects...
[WARNING] [yoriwake] maven-version: Maven 3.6.3 is older than 3.9.0; yoriwake does nothing in this build
[INFO] ------------------------------------------------------------------------
[INFO] Reactor Build Order:
[INFO] 
[INFO] shenyu                                                             [pom]
[INFO] shenyu-common                                                      [jar]
"""


def case_a_declined_build_names_the_decline_kind_not_no_record():
    failures = 0
    directory = tempfile.mkdtemp(prefix="history-declined-")
    TMP.append(directory)
    log = os.path.join(directory, "0003-select.log")
    with open(log, "w") as handle:
        handle.write(SHENYU_SELECT_LOG)
    declines, floor = hr.log_declines(log)
    shenyu = hr.cause_fields({}, 10, 10, declines, floor)
    if shenyu != {"cause": "declined:maven-version",
                  "cause_detail": "[yoriwake] maven-version: Maven 3.6.3 is older than 3.9.0; "
                                  "yoriwake does nothing in this build"}:
        failures += fail(f"a build declined below the Maven floor: {shenyu}")
    executions = {"web surefire:test (default-test)": "surefire-version",
                  "core surefire:test (default-test)": "fork-count",
                  "api surefire:test (default-test)": "surefire-version"}
    got = hr.cause_fields({"web": None}, 10, 10, executions)
    if got["cause"] != "declined:surefire-version" or not got["cause_detail"].startswith("3 declined: "):
        failures += fail(f"declined executions with no record: {got}")
    partial = hr.cause_fields({"a": _record(included=SUITE), "b": _record(included=SUITE)}, 4, 4,
                              {"web surefire:test (default-test)": "surefire-version"})
    if partial["cause"] != "wide:COVERS_CHANGE" or (partial.get("causes") or {}).get(
            "web surefire:test (default-test)", {}).get("cause") != "declined:surefire-version":
        failures += fail(f"a reactor declined in part lost its cause or the decline: {partial}")
    if hr.cause_fields({}, 4, 4, {})["cause"] != "no-record":
        failures += fail("no record and no decline is not no-record")
    printed = {":other": "no-host-plugin", ":app:test": "configuration-cache", "*": "maven-version"}
    own = hr.own_declines(printed, {"module": "app"})
    if own != {":app:test": "configuration-cache", "*": "maven-version"}:
        failures += fail(f"the measured task's declines: {own}")
    unrelated = hr.own_declines({":other": "no-host-plugin"}, {"module": "app"})
    if hr.cause_fields({}, 4, 4, unrelated)["cause"] != "no-record":
        failures += fail("another project's decline relabelled a missing record")
    root = hr.own_declines({":": "isolated-projects", ":test": "gradle-too-old", ":lib": "x"}, {})
    if root != {":": "isolated-projects", ":test": "gradle-too-old"}:
        failures += fail(f"a root build's own declines: {root}")
    stubs = Stubs()
    plain = stubs.select

    def select(base):
        arm = plain(base)
        arm.records, arm.declines, arm.floor = {}, {"*": "maven-version"}, None
        return arm
    stubs.select = select
    _, rows = walk(stubs, pairs("c1"))
    if rows[0].get("cause") != "declined:maven-version":
        failures += fail(f"the walk's row of a declined build: {rows[0]}")
    return failures


def _verdict(text, status=hr.OK, measured=None):
    directory = tempfile.mkdtemp(prefix="history-preflight-")
    TMP.append(directory)
    log = os.path.join(directory, "preflight.log")
    with open(log, "w") as handle:
        handle.write(text)
    return hr.preflight_verdict(log, status, measured)


def case_the_preflight_takes_out_only_a_project_the_plugin_declines_outright():
    failures = 0
    attached = "[INFO] [yoriwake] attached to Maven 3.9.16\n"
    declined = ("[WARNING] [yoriwake] {name} surefire:test (default-test) declined, surefire-version: "
                "maven-surefire-plugin 3.0.0-M4 is older than 3.0.0; every test runs\n")
    scope = "[DEBUG] [yoriwake] api surefire:test (default-test): scope Applied\n"
    cases = (
        (SHENYU_SELECT_LOG, hr.OK, (hr.DECLINED, "maven-version")),
        (attached + declined.format(name="web") + declined.format(name="core"), hr.OK,
         (hr.DECLINED, "surefire-version")),
        (attached + declined.format(name="web") + scope, hr.OK, (hr.ATTACHED, None)),
        ("[ERROR] BUILD FAILURE\n", hr.BUILD_FAILED, (hr.UNDECIDED, None)),
        ("[INFO] BUILD SUCCESS\n", hr.OK, (hr.UNDECIDED, None)),
    )
    for text, status, wanted in cases:
        got = _verdict(text, status)
        if (got["verdict"], got["kind"]) != wanted:
            failures += fail(f"the preflight of {text!r} gave {got}, wanted {wanted}")
    if not _verdict(SHENYU_SELECT_LOG)["detail"].startswith("[yoriwake] maven-version: Maven 3.6.3"):
        failures += fail("the build-wide decline's detail is not the plugin's line")
    planned = [{"project": "shenyu", "shard": i, "of": 2} for i in (1, 2)] + \
        [{"project": "moshi", "shard": 1, "of": 1}]
    verdicts = [{"project": "shenyu", "verdict": hr.DECLINED, "kind": "maven-version",
                 "detail": "[yoriwake] maven-version: Maven 3.6.3 is older than 3.9.0"},
                {"project": "other", "verdict": hr.UNDECIDED, "kind": None, "detail": "x"}]
    if hr.without_declined(planned, verdicts) != planned[2:]:
        failures += fail(f"the declined project's shards were kept: "
                         f"{hr.without_declined(planned, verdicts)}")
    directory = tempfile.mkdtemp(prefix="history-preflight-merge-")
    TMP.append(directory)
    _shard(directory, "moshi", [{"sha": "c1", "parent": "c0", "outcome": hr.MEASURED,
                                 "selected_executions": 1, "full_executions": 2, "at_risk": [],
                                 "missed": [], "flaky": [], "failing_both": 0}])
    merged = hr.merge(directory, planned, verdicts)
    if merged["missing"] or [(e["project"], e["cause"]) for e in merged["not_measured"]] != \
            [("shenyu", "declined:maven-version")]:
        failures += fail(f"the merge of a declined project: missing {merged['missing']}, "
                         f"not measured {merged['not_measured']}")
    if "- shenyu shared: `declined:maven-version`: [yoriwake] maven-version" not in hr.page(merged):
        failures += fail(f"the page does not name the declined project:\n{hr.page(merged)}")
    preflight = os.path.join(directory, "preflight.json")
    with open(preflight, "w") as handle:
        json.dump(verdicts, handle)
    out = os.path.join(directory, "out", "history.json")
    if hr.main(["merge", directory, "--plan", json.dumps(planned), "--out", out,
                "--preflight", preflight]) != 1:
        failures += fail("a declined project did not fail the merge")
    if hr.main(["merge", directory, "--plan", json.dumps(planned[2:]), "--out", out,
                "--preflight", os.path.join(directory, "absent.json")]) != 0:
        failures += fail("a merge without a preflight file did not merge as before")
    return failures


def case_failures_at_risk_in_tests_the_commit_left_unchanged_are_counted_apart():
    """Only a failing test whose own class the commit left alone could be missed."""
    failures = 0
    root = os.path.join(tempfile.mkdtemp(prefix="history-unchanged-"), "repo")
    TMP.append(os.path.dirname(root))
    repo = Repo(root)
    repo.commit("base", {"src/test/java/a/T.java": "t", "src/test/resources/a/U.txt": "u"})
    repo.commit("c1", {"src/test/java/a/T.java": "t2", "src/test/kotlin/a/V.kt": "v",
                       "src/test/resources/a/U.txt": "u2"})
    paths = hr.changed_paths(root, repo.shas["base"], repo.shas["c1"])
    if paths != {"src/test/java/a/T.java", "src/test/kotlin/a/V.kt", "src/test/resources/a/U.txt"}:
        failures += fail(f"the commit's changed paths: {paths}")
    if hr.changed_paths(root, "absent", repo.shas["c1"]) is not None:
        failures += fail("an unknown parent did not leave the paths unknown")
    full = report(["a.T::x", "a.T$Inner::y", "a.V::z", "a.U::w", "a.W::v"],
                  ["a.T::x", "a.T$Inner::y", "a.V::z", "a.U::w", "a.W::v"])
    row = hr.measure(report(["a.T::x"]), full, report([]), lambda t, m: False, changed=paths)
    if row["at_risk_unchanged"] != ["a.U::w", "a.W::v"]:
        failures += fail("a changed or added class (nested, Kotlin), or a changed resource, was "
                         f"counted wrongly: {row['at_risk_unchanged']}")
    if "at_risk_unchanged" in hr.measure(report([]), full, report([]), lambda t, m: False):
        failures += fail("a pair without its changed paths claimed a split")
    stubs = Stubs(full={"c1": (hr.OK, ["T::a", "U::d"]), "c2": (hr.OK, ["U::d"])},
                  selected={"c1": ["T::a", "T::b"]})
    asked = []
    _, rows = hr.walk(pairs("c1", "c2"), prepare=stubs.prepare, record=stubs.record,
                      select=stubs.select, rerun_alone=stubs.rerun_alone, budget_seconds=1e9,
                      clock=Clock(),
                      changed=lambda pair: asked.append(pair["sha"]) or {"src/test/java/T.java"})
    if asked != ["c1", "c2"] or [r["at_risk_unchanged"] for r in rows] != [["U::d"], []]:
        failures += fail(f"the walk's unchanged split: {asked}, {rows}")
    sums = hr.sums(rows)
    if (sums["at_risk_unchanged"], sums["at_risk_unchanged_narrowed"]) != (1, 1):
        failures += fail(f"the unchanged sums: {sums}")
    page = hr.page({"projects": {"demo": {"sums": sums, "first": "c1", "last": "c2",
                                          "rows": rows}}, "missing": [], "caveats": []})
    if "| Unchanged tests at risk (narrowed) |" not in page or "| 1 of 2 | 1 of 2 | 1 (1) |" \
            not in page:
        failures += fail(f"the page's unchanged column:\n{page}")
    old = [{k: v for k, v in r.items() if k != "at_risk_unchanged"} for r in rows]
    if hr.sums(old)["at_risk_unchanged"] is not None:
        failures += fail("rows written before the split summed to a count")
    return failures


def case_red_commits_are_one_commit_shards_kept_apart_from_the_window():
    failures = 0
    directory = tempfile.mkdtemp(prefix="history-red-")
    TMP.append(directory)
    projects = os.path.join(directory, "projects")
    os.makedirs(projects)
    red_sha, other = "a" * 40, "b" * 40
    with open(os.path.join(projects, "demo.toml"), "w") as handle:
        handle.write('url = "u"\ncommit = "pin"\n\n[[history_red]]\ncommit = "' + red_sha
                     + '"\nwhy = "fails T"\n\n[[history_red]]\ncommit = "' + other
                     + '"\nwhy = "fails U"\n')
    for mode in ("full", "latest"):
        planned = hr.plan(["demo"], mode, (), projects_dir=projects, tip=lambda url: "tip")
        red = [e for e in planned if e.get("red")]
        if [(e["shard"], e["of"], e["args"][:6], e["why"]) for e in red][:1] != \
                [("red-aaaaaaaaaaaa", 1, ["--from", f"{red_sha}^1", "--to", red_sha, "--shard",
                                          "1/1"], "fails T")] or len(red) != 2 \
                or "--isolated" not in red[0]["args"]:
            failures += fail(f"the {mode} plan's red entries: {red}")
    window = [e for e in planned if not e.get("red")]
    if any("--isolated" in e["args"] for e in window):
        failures += fail("the window walked the isolated map without being asked")
    maven = [e for e in hr.plan(["commons-io"], "full", tip=None) if e.get("red")]
    if not maven or "--isolated" in maven[0]["args"]:
        failures += fail(f"a Maven project's red commit: {maven}")
    stubs = Stubs()
    _, walked = walk(stubs, pairs("c1", "c2"))
    _shard(directory, "demo", walked, of=window[0]["of"])
    measured = {"sha": red_sha, "parent": "p", "outcome": hr.MEASURED, "selected_executions": 1,
                "full_executions": 4, "narrowed": True, "at_risk": ["T::a", "T::b"],
                "at_risk_unchanged": ["T::a", "T::b"], "missed": ["T::b"], "flaky": [],
                "failing_both": 0, "isolated": {"missed": []}}
    with open(os.path.join(directory, hr.shard_file("demo", red[0]["shard"], 1)), "w") as handle:
        json.dump({"schema": hr.SCHEMA, "project": "demo", "rows": [measured]}, handle)
    merged = hr.merge(directory, window[:1] + red)
    if set(merged["red"]["demo"]) != {red_sha} or merged["projects"]["demo"]["sums"]["drawn"] != 2:
        failures += fail(f"the red row was not kept apart: {merged['red']}, "
                         f"{merged['projects']['demo']['sums']}")
    if merged["missing"] != [f"demo red {other[:12]}: no readable file"]:
        failures += fail(f"a red shard with no file, or the window's continuity: "
                         f"{merged['missing']}")
    page = hr.page(merged)
    if "### Red commits" not in page or \
            f"| demo | {red_sha[:12]} | measured | 2 | 2 | yes | 1 | 0 | fails T |" not in page \
            or "- demo red: `shard-failed`" not in page:
        failures += fail(f"the page's red commits:\n{page}")
    for isolated, unchanged, cause in (
            ({"select_status": hr.BUILD_FAILED}, ["T::a"], "select-build-failed"),
            ({"missed": [], "selected_executions": 1}, [], "not-red")):
        with open(os.path.join(directory, hr.shard_file("demo", red[0]["shard"], 1)), "w") as handle:
            json.dump({"schema": hr.SCHEMA, "project": "demo", "isolated": True, "rows": [
                {**measured, "isolated": isolated, "at_risk_unchanged": unchanged}]}, handle)
        got = [(e["arm"], e["cause"]) for e in hr.merge(directory, window[:1] + red[:1])
               ["not_measured"]]
        if not any(c == cause for _, c in got):
            failures += fail(f"a red commit's {cause} was not named: {got}")
    with open(os.path.join(directory, hr.shard_file("demo", red[0]["shard"], 1)), "w") as handle:
        json.dump({"schema": hr.SCHEMA, "project": "demo", "rows": [measured]}, handle)
    with open(os.path.join(directory, hr.shard_file("demo", red[1]["shard"], 1)), "w") as handle:
        json.dump({"schema": hr.SCHEMA, "project": "demo", "rows": [
            {"sha": other, "parent": "p", "outcome": hr.EXCLUDED, "reason": "does-not-build"}]},
            handle)
    merged = hr.merge(directory, window[:1] + red)
    if merged["missing"] != [f"demo red {other[:12]}: excluded does-not-build"] \
            or f"| demo | {other[:12]} | excluded does-not-build |" not in hr.page(merged):
        failures += fail(f"an excluded red commit: {merged['missing']}\n{hr.page(merged)}")
    return failures


def case_a_set_run_named_all_walks_every_project_with_an_entry_or_a_red_commit():
    failures = 0
    directory = tempfile.mkdtemp(prefix="history-all-")
    TMP.append(directory)
    for name, red in (("drawn", ""), ("failing", '\n[[history_red]]\ncommit = "' + "b" * 40
                                      + '"\nwhy = "fails T"\n'), ("gone", ""), ("other", "")):
        with open(os.path.join(directory, f"{name}.toml"), "w") as handle:
            handle.write(f'url = "u"\ncommit = "pin"\n{red}')
    listed = os.path.join(directory, "set.list")
    with open(listed, "w") as handle:
        for name, sha, retired in (("drawn", "1" * 40, ""), ("gone", "2" * 40, "0.12: gone")):
            handle.write(f'[[entry]]\nproject = "{name}"\ncommit = "{sha}"\nkind = "resource"\n'
                         f'why = "drawn"\nadded = "0.11"\n'
                         + (f'retired = "{retired}"\n' if retired else ""))
    planned = hr.plan(["all"], "set", projects_dir=directory, set_path=listed, version="v")
    if [(e["project"], e["shard"]) for e in planned] != [("drawn", "set-" + "1" * 12),
                                                         ("failing", "red-" + "b" * 12)]:
        failures += fail(f"a set run of all projects planned {planned}")
    for names, mode in ((["all"], "latest"), (["all"], "full"), (["all", "drawn"], "set")):
        try:
            hr.plan(names, mode, projects_dir=directory, set_path=listed, version="v",
                    tip=lambda url: "tip")
        except SystemExit as refused:
            if "pass it alone, with --window set" not in str(refused):
                failures += fail(f"{names} {mode}: {refused}")
        else:
            failures += fail(f"{names} was planned with --window {mode}")
    return failures


def case_a_set_run_is_compared_with_an_earlier_one_over_the_entries_both_measured():
    failures = 0

    def merged(rows):
        return {"projects": {"p": {"rows": rows}}}

    def row(digit, selected=1, outcome=hr.MEASURED, **fields):
        counts = ({"selected_executions": selected, "full_executions": 10, "narrowed": selected < 10,
                   "at_risk": ["T::a"], "missed": [], "flaky": [], "failing_both": 0}
                  if outcome == hr.MEASURED else {"reason": "does-not-build"})
        return {"sha": digit * 40, "kind": "resource", "outcome": outcome, **counts, **fields}

    now = merged([row("1", 2), row("2", 5), row("3", 9), row("4", outcome=hr.EXCLUDED),
                  row("5", 7, outside_draw=True), row("7", 3)])
    then = merged([row("1", 4), row("2", 5), row("4", 8), row("5", 1, outside_draw=True),
                   row("7", outcome=hr.EXCLUDED),
                   row("6", 1)])
    page = "\n".join(hr.against_lines(now, then, "77"))
    for wanted in ("Over the 2 entries of the set both runs measured, of 5 walked here",
                   "| run 77 | 9 / 20 | 55.0% | 0 of 2 |", "| this run | 7 / 20 | 65.0% | 0 of 2 |",
                   "- p 111111111111 (resource): selected 4 before, 2 now",
                   "- p 444444444444: left out, excluded in this one (does-not-build)",
                   "- p 777777777777: left out, excluded in that run (does-not-build)"):
        if wanted not in page:
            failures += fail(f"the comparison lacks {wanted!r}:\n{page}")
    if any(digit * 12 in page for digit in "2356"):
        failures += fail(f"an unchanged entry, one of a single run or one outside the draw was "
                         f"named:\n{page}")
    whole = {"projects": {"p": {"rows": now["projects"]["p"]["rows"], "first": "a", "last": "b",
                                "sums": hr.sums(now["projects"]["p"]["rows"])}},
             "missing": [], "caveats": []}
    if "## Against run 77" not in hr.page(whole, ("77", then)) or "## Against run" in hr.page(whole):
        failures += fail("the page compares only when asked to, and then does")
    same = "\n".join(hr.against_lines(now, now, "77"))
    if "No entry selected another number of tests." not in same:
        failures += fail(f"the same run twice:\n{same}")
    for earlier in (merged([row("6")]), merged([{"sha": "1" * 40, "outcome": hr.MEASURED}])):
        page = "\n".join(hr.against_lines(now, earlier, "77"))
        if "No entry was measured in both runs." not in page or "| this run" in page:
            failures += fail(f"no common entry:\n{page}")
    return failures


def case_many_missed_tests_of_one_class_cost_at_most_three_lone_runs_per_commit():
    failures = 0
    builds = hr.Builds.__new__(hr.Builds)
    builds.reactor, builds.maven, builds.alone, builds.counter, builds.logs = \
        False, False, {}, 0, "/logs"
    builds.checkout, builds.project, builds.task = "/c", {}, ":test"
    builds.report_paths = lambda: []
    runs = []
    builds.run = type("Run", (), {"TIMING_ARM_FLAGS": [], "gradle": staticmethod(
        lambda checkout, project, args, log: runs.append(args[2]) or (1, 1.0))})
    keys = [("C", f"t{i}") for i in range(50)]
    saved = hr.read_reports
    hr.read_reports = lambda paths, since: report([f"C::t{i}" for i in range(50)],
                                                  [f"C::t{i}" for i in range(50)])
    try:
        if any(builds.rerun_alone(k, "") for k in keys) or len(runs) != hr.RERUNS:
            failures += fail(f"50 failing tests of one class ran it alone {len(runs)} times")
        builds.alone.clear()
        builds.rerun_alone(keys[0], "")
        if len(runs) != 2 * hr.RERUNS:
            failures += fail("the next commit reused the last commit's lone runs")
    finally:
        hr.read_reports = saved
    return failures

POM = ("<project><parent><groupId>org.demo</groupId></parent>"
       "<artifactId>{artifact}</artifactId></project>")


RAN = "[INFO] --- surefire:3.2.5:test (default-test) @ demo-util ---\n[INFO] BUILD SUCCESS\n"


def _module_builds(project, log_text=RAN):
    """A real `Builds` of a Maven `project` over a temporary checkout whose measured module's POM
    names `demo-util`, its Maven runs recorded instead of run, each writing `log_text`."""
    checkout = tempfile.mkdtemp(prefix="history-module-")
    TMP.append(checkout)
    module = project.get("module") or ""
    os.makedirs(os.path.join(checkout, module), exist_ok=True)
    with open(os.path.join(checkout, module, "pom.xml"), "w") as handle:
        handle.write(POM.format(artifact="demo-util"))
    builds = hr.Builds(project, checkout, os.path.join(checkout, "logs"))
    calls = []
    def maven(arguments, log, select=False, timeout=None):
        calls.append(arguments)
        with open(log, "w") as handle:
            handle.write(log_text)
        return hr.OK, 1.0
    builds._maven = maven
    return builds, calls


def case_a_module_scoped_maven_project_walks_its_measured_module():
    """As the sweep runs it: the module and its upstream, only the measured execution's tests."""
    failures = 0
    builds, calls = _module_builds({"name": "camel", "build": "maven", "module": "core/camel-util"})
    builds.record()
    builds.select("base")
    builds._run_alone("a.T", "core/camel-util", 0)
    head = ["-pl", "core/camel-util", "-am", "test", "-DskipTests",
            "-Dmaven.test.failure.ignore=true"]
    wanted = [head, head + ["-Dyoriwake.select", "-Dyoriwake.base=base"],
              ["-pl", "core/camel-util", "-am", "test", "-DskipTests", "-Dtest=a.T",
               "-Dsurefire.failIfNoSpecifiedTests=false", "-Dyoriwake.enabled=false",
               "-Dmaven.test.failure.ignore=true"]]
    if calls != wanted:
        failures += fail(f"the module walk's commands: {calls}")
    reports = os.path.join(builds.checkout, "core/camel-util/target/surefire-reports")
    os.makedirs(reports)
    open(os.path.join(reports, "TEST-a.T.xml"), "w").close()
    if builds.report_paths() != [os.path.join(reports, "TEST-a.T.xml")]:
        failures += fail(f"the module walk's reports: {builds.report_paths()}")
    if builds._module_of(os.path.join(reports, "TEST-a.T.xml")) != "core/camel-util":
        failures += fail("a module walk's report is not the module's")
    key = "org.demo:demo-util:maven-surefire-plugin:default-test"
    found = hr.maven_build.map_dir_of(builds.checkout, key)
    os.makedirs(found)
    open(os.path.join(found, "coverage.tsv"), "w").close()
    if builds.map_dirs() != [found]:
        failures += fail(f"the module walk's map: {builds.map_dirs()}")
    declines = {"*": "maven-version", "demo-util surefire:test (default-test)": "x",
                "demo-core surefire:test (default-test)": "y"}
    if hr.own_maven_declines(declines, builds._measured_name()) != \
            {"*": "maven-version", "demo-util surefire:test (default-test)": "x"}:
        failures += fail("an upstream module's decline was kept as the measured execution's")
    root, calls = _module_builds({"name": "jsoup", "build": "maven", "module": "",
                                  "test_plugin": "failsafe", "execution": "default"})
    root.record()
    if calls != [["verify", "-DskipTests", "-Dmaven.test.failure.ignore=true"]]:
        failures += fail(f"the root module walk's command: {calls}")
    reports = os.path.join(root.checkout, "target", "failsafe-reports")
    os.makedirs(reports)
    open(os.path.join(reports, "TEST-b.xml"), "w").close()
    if root.report_paths() != [os.path.join(reports, "TEST-b.xml")]:
        failures += fail(f"the root module's failsafe reports: {root.report_paths()}")
    builds, calls = _module_builds({"name": "camel", "build": "maven", "module": "core/camel-util"})
    builds.explain("base")
    if calls[0][:4] != ["-pl", "core/camel-util", "-am", "test-compile"]:
        failures += fail(f"the module walk's explain: {calls}")
    whole, calls = _module_builds({"name": "shenyu", "build": "maven", "module": "m",
                                   "scope": "reactor"})
    whole.record()
    whole.explain("base")
    if calls[0] != ["test", "-Dmaven.test.failure.ignore=true"] or calls[1][0] != "test-compile":
        failures += fail(f"a reactor's commands changed: {calls}")
    return failures


def case_a_module_walk_run_that_measured_other_tests_is_not_measured():
    """As the sweep refuses such an arm: another execution's tests ran beside the measured one, or
    the full run's measured execution never ran."""
    failures = 0
    project = {"name": "camel", "build": "maven", "module": "core/camel-util"}
    other = RAN + "[INFO] --- surefire:3.2.5:test (slow) @ demo-util ---\n"
    builds, _ = _module_builds(project, other)
    for arm in (builds.record(), builds.select("base")):
        if arm.status != hr.INVALID or "demo-util surefire (slow)" not in arm.detail:
            failures += fail(f"a run beside another execution: {arm.status} {arm.detail}")
    builds, _ = _module_builds(project, "[INFO] BUILD SUCCESS\n")
    if builds.record().status != hr.INVALID or builds.select("base").status != hr.OK:
        failures += fail("a full run whose measured execution never ran was measured")
    builds, _ = _module_builds(project)
    if builds.record().status != hr.OK:
        failures += fail("a full run of the measured execution alone was not ok")

    class Invalid(Stubs):
        def select(self, base):
            return hr.Arm(hr.INVALID, detail="tests of x ran beside the measured execution")
    _, rows = walk(Invalid(), pairs("c1"))
    if (rows[0].get("reason"), rows[0].get("detail")) != \
            ("select-failed", "tests of x ran beside the measured execution"):
        failures += fail(f"the row of an invalid selecting run: {rows[0]}")
    return failures


def case_a_module_walk_preflight_validates_the_module_and_names_its_execution():
    failures = 0
    measured = "demo-util surefire:test (default-test)"
    log_text = ("[INFO] [yoriwake] attached to Maven 3.9.16\n"
                f"[DEBUG] [yoriwake] {measured}: scope Applied\n")
    project = {"name": "camel", "build": "maven", "module": "core/camel-util"}
    builds, calls = _module_builds(project, log_text)

    class Recorded(hr.Builds):
        def __init__(self, *args, **kwargs):
            super().__init__(*args, **kwargs)
            self._maven = builds._maven

    saved = (hr.Builds, hr.stage_commit)
    hr.Builds, hr.stage_commit = Recorded, lambda project, checkout, sha: sha
    try:
        got = hr.preflight(project, builds.checkout, "sha", builds.logs)
        if calls != [["-pl", "core/camel-util", "-am", "validate", hr.PREFLIGHT_DEBUG]] \
                or got["verdict"] != hr.ATTACHED:
            failures += fail(f"the module preflight: {calls} gave {got}")
        def no_jdk(*args, **kwargs):
            raise SystemExit("needs JDK 25; none was found")
        builds._maven = no_jdk
        if hr.preflight(project, builds.checkout, "sha", builds.logs)["verdict"] != hr.UNDECIDED:
            failures += fail("a preflight job lacking the project's JDK refused the project")
        os.remove(os.path.join(builds.checkout, "core/camel-util/pom.xml"))
        try:
            hr.preflight(project, builds.checkout, "sha", builds.logs)
            failures += fail("a module whose POM is gone was not refused")
        except SystemExit:
            pass
    finally:
        hr.Builds, hr.stage_commit = saved
    return failures


def case_a_module_walk_preflight_counts_only_the_measured_execution():
    failures = 0
    measured = "demo-util surefire:test (default-test)"
    log = ("[INFO] [yoriwake] attached to Maven 3.9.16\n"
           "[DEBUG] [yoriwake] demo-parent surefire:test (default-test): scope Applied\n"
           f"[WARNING] [yoriwake] {measured} declined, surefire-version: too old\n")
    got = _verdict(log, measured=measured)
    if (got["verdict"], got["kind"]) != (hr.DECLINED, "surefire-version") \
            or measured not in got["detail"]:
        failures += fail(f"an upstream module's scope line made the measured one attached: {got}")
    if _verdict(log)["verdict"] != hr.ATTACHED:
        failures += fail("a reactor's preflight no longer counts every execution")
    scoped = log + f"[DEBUG] [yoriwake] {measured}: scope Applied\n"
    if _verdict(scoped, measured=measured)["verdict"] != hr.ATTACHED:
        failures += fail("the measured execution's own scope line did not count")
    return failures


def case_a_project_the_preflight_cannot_walk_is_refused_and_the_rest_still_checked():
    failures = 0
    directory = tempfile.mkdtemp(prefix="history-refused-")
    TMP.append(directory)
    import run  # noqa: PLC0415
    planned = [{"project": "camel", "shard": 1, "of": 1, "args": []},
               {"project": "dubbo", "shard": 1, "of": 1, "args": []}]

    class Fake:
        def __init__(self, project, checkout, logs):
            if project["name"] == "camel":
                raise SystemExit("camel: cannot be walked")

        def _module_scoped(self):
            return False

        def _scope_args(self):
            return []

        def _maven(self, arguments, log, timeout=None):
            return hr.OK, 1.0

    saved = (hr.load_project, run.checkout_project, hr.start_of, hr.Builds, hr.stage_commit)
    hr.load_project = lambda path: {"name": os.path.basename(path)[:-5], "build": "maven"}
    run.checkout_project = lambda project: directory
    hr.start_of = lambda checkout, args: "sha"
    hr.Builds = Fake
    hr.stage_commit = lambda project, checkout, sha: sha
    out, shards = os.path.join(directory, "preflight.json"), os.path.join(directory, "shards.json")
    try:
        hr.main(["preflight", "--plan", json.dumps(planned), "--logs", directory, "--out", out,
                 "--shards", shards])
    finally:
        hr.load_project, run.checkout_project, hr.start_of, hr.Builds, hr.stage_commit = saved
    with open(out) as handle:
        verdicts = json.load(handle)
    if [(v["project"], v["verdict"]) for v in verdicts] != \
            [("camel", hr.REFUSED), ("dubbo", hr.UNDECIDED)] \
            or verdicts[0]["detail"] != "camel: cannot be walked":
        failures += fail(f"the preflight's verdicts: {verdicts}")
    with open(shards) as handle:
        if [e["project"] for e in json.load(handle)] != ["dubbo"]:
            failures += fail("the refused project's shards were kept")
    merged = hr.merge(directory, planned, verdicts)
    refused = [e for e in merged["not_measured"] if e["project"] == "camel"]
    if [(e["cause"], e["status"], e["cause_detail"]) for e in refused] != \
            [(hr.REFUSED, hr.NOT_MEASURED, "camel: cannot be walked")]:
        failures += fail(f"the merge of a refused project: {merged['not_measured']}")
    return failures

def case_a_commit_stages_whatever_its_empty_sources_named_for_the_sweep():
    """The sweep's `drop_empty_sources` is not applied: a path the commit deleted refuses nothing,
    and one present is left in the tree."""
    failures = 0
    root = os.path.join(tempfile.mkdtemp(prefix="history-empty-sources-"), "repo")
    TMP.append(os.path.dirname(root))
    repo = Repo(root)
    repo.commit("base", {"a/Empty.kt": "", "a/Main.kt": "package a"})
    repo.commit("gone", {"a/Empty.kt": None})
    project = {"name": "demo", "drop_empty_sources": ["a/Empty.kt"]}
    if hr.stage_commit(project, root, repo.shas["gone"]) != repo.shas["gone"]:
        failures += fail("a commit that deleted a dropped path was not staged as itself")
    if hr.stage_commit(project, root, repo.shas["base"]) != repo.shas["base"] \
            or repo.read("a/Empty.kt") != "":
        failures += fail("a dropped path present at the commit was staged out of its tree")
    return failures


class Carried(Stubs):
    """A fake map: a full run writes `record-<sha>` and captures the staged commit; a selecting
    run reads it, then writes `select-<sha>`, and refreshes the capture only at `refresh`."""

    def __init__(self, refresh=(), **kw):
        super().__init__(**kw)
        self.map, self.capture, self.refresh, self.read, self.kept = None, None, set(refresh), [], 0

    def record(self):
        arm = super().record()
        self.map, self.capture = f"record-{self.at}", f"staged-{self.at}"
        return arm

    def select(self, base):
        self.read.append((self.at, self.map))
        self.map = f"select-{self.at}"
        if self.at in self.refresh:
            self.capture = f"staged-{self.at}"
        return super().select(base)

    def keep(self, action):
        self.kept += 1
        saved = (self.map, self.capture)
        try:
            return action()
        finally:
            self.map, self.capture = saved

    def captures(self):
        return {"m": self.capture}


def carried_walk(stubs, window, budget=1e9):
    return hr.walk(window, prepare=stubs.prepare, record=stubs.record, select=stubs.select,
                   rerun_alone=stubs.rerun_alone, budget_seconds=budget, clock=Clock(),
                   keep=stubs.keep, captures=stubs.captures)


TRUTH = ("full_executions", "full_skipped", "failed_at_parent", "failed_at_commit", "at_risk",
         "failing_both")


def case_a_carried_map_is_the_one_the_selecting_runs_left_never_a_full_runs():
    failures = 0
    full = {"c2": (hr.OK, ["T::b"])}
    carried, parent = Carried(full=dict(full)), Carried(full=dict(full))
    _, rows = carried_walk(carried, pairs("c1", "c2", "c3"))
    _, per_parent = walk(parent, pairs("c1", "c2", "c3"))
    if carried.read != [("c1", "record-p0"), ("c2", "select-c1"), ("c3", "select-c2")]:
        failures += fail(f"the carried walk's selecting runs read {carried.read}")
    if parent.read != [("c1", "record-p0"), ("c2", "record-c1"), ("c3", "record-c2")]:
        failures += fail(f"the per-parent walk's selecting runs read {parent.read}")
    if carried.kept != 3 or parent.kept:
        failures += fail(f"full runs kept: carried {carried.kept}, per-parent {parent.kept}")
    selects = [c for c in carried.calls if c[0] == "select"]
    if selects != [("select", "c1", "staged-p0"), ("select", "c2", "staged-p0"),
                   ("select", "c3", "staged-p0")] or {r["base"] for r in rows} != {"capture"}:
        failures += fail(f"the carried bases were not the map's capture: {selects}")
    for mine, theirs in zip(rows, per_parent):
        if {k: mine.get(k) for k in TRUTH} != {k: theirs.get(k) for k in TRUTH}:
            failures += fail(f"truth differs between the walks: {mine} against {theirs}")
    if any("map" in row or "age" in row for row in per_parent):
        failures += fail(f"a per-parent row carries a map age: {per_parent}")
    return failures


def case_a_carried_walk_selects_through_a_commit_without_truth():
    failures = 0
    stubs = Carried(full={"c2": (hr.BUILD_FAILED, ())})
    _, rows = carried_walk(stubs, pairs("c1", "c2", "c3", "c4"))
    got = [(row["outcome"], row.get("reason")) for row in rows]
    want = [(hr.MEASURED, None), (hr.EXCLUDED, "does-not-build"),
            (hr.EXCLUDED, "parent-did-not-build"), (hr.MEASURED, None)]
    if got != want:
        failures += fail(f"outcomes after an unbuildable commit: {got}")
    if ("select", "c3", "staged-p0") not in stubs.calls or rows[2].get("age") != 3:
        failures += fail(f"the commit after it did not select on the carried map: {rows[2]}")
    if stubs.read[-1] != ("c4", "select-c3") or stubs.kept != 4:
        failures += fail(f"the map did not carry through: {stubs.read}, kept {stubs.kept}")
    return failures


def case_a_carried_walk_runs_nothing_at_an_unstaged_commit_and_keeps_its_map():
    failures = 0
    stubs = Carried(staging=["c1"])
    _, rows = carried_walk(stubs, pairs("c1", "c2", "c3"))
    if [row.get("reason") for row in rows] != ["not-staged", "parent-not-staged", None]:
        failures += fail(f"an unstaged commit: {rows}")
    if [c for c in stubs.calls if c[1:2] == ("c1",) and c[0] != "prepare"]:
        failures += fail(f"something ran at the unstaged commit: {stubs.calls}")
    if stubs.read != [("c2", "record-p0"), ("c3", "select-c2")]:
        failures += fail(f"the map did not carry past the unstaged commit: {stubs.read}")
    return failures


def case_a_carried_walk_whose_first_recording_failed_carries_the_next_one():
    failures = 0
    stubs = Carried(full={"p0": (hr.BUILD_FAILED, ())})
    _, rows = carried_walk(stubs, pairs("c1", "c2", "c3"))
    if [row.get("reason") for row in rows] != ["parent-did-not-build", None, None]:
        failures += fail(f"after a failed first recording: {rows}")
    if stubs.read != [("c2", "record-c1"), ("c3", "select-c2")] or stubs.kept != 2:
        failures += fail(f"the first map was not c1's: {stubs.read}, kept {stubs.kept}")
    if [row.get("age") for row in rows[1:]] != [1, 2] \
            or [c[2] for c in stubs.calls if c[0] == "select"] != ["staged-c1", "staged-c1"]:
        failures += fail(f"ages and bases from the first map that recorded: {rows}")
    budget = Carried()
    _, rows = carried_walk(budget, pairs("c1"), budget=0)
    if rows[0].get("reason") != "budget" or budget.read or budget.kept:
        failures += fail(f"a carried walk out of budget ran: {rows}")
    return failures


def case_a_carried_row_says_how_old_its_map_was():
    failures = 0
    stubs = Carried()
    _, rows = carried_walk(stubs, pairs("c1", "c2", "c3"))
    if [(r["age"], r["map"]["m"]["age"], r["map"]["m"]["refreshed"]) for r in rows] != \
            [(1, 1, False), (2, 2, False), (3, 3, False)]:
        failures += fail(f"ages over an unchanged capture: {rows}")
    stubs = Carried(refresh=["c2"])
    _, rows = carried_walk(stubs, pairs("c1", "c2", "c3"))
    got = [(r["age"], r["map"]["m"]["age"], r["map"]["m"]["refreshed"]) for r in rows]
    if got != [(1, 1, False), (2, 0, True), (1, 1, False)]:
        failures += fail(f"ages over a refresh at the second commit: {got}")
    if [c[2] for c in stubs.calls if c[0] == "select"] != ["staged-p0", "staged-p0", "staged-c2"]:
        failures += fail(f"the base did not follow the refreshed capture: {stubs.calls}")
    row = {}
    if hr._carried_base(row, {"a": "s0", "b": "s3"}, "parent") != "parent" \
            or row["base"] != "parent":
        failures += fail(f"maps of two captures did not base on the parent: {row}")
    if hr._carried_base(row, {"a": None}, "parent") != "parent":
        failures += fail("a map without a capture did not base on the parent")
    index = {"s0": 0, "s3": 3}
    row = {}
    hr._map_fields(row, {"a": "s0", "b": "s3"}, {"a": "s0", "b": "s3"}, index, 4)
    if row["age"] != 4 or row["map"]["b"]["age"] != 1:
        failures += fail(f"a reactor's row is not aged by its oldest map: {row}")
    hr._map_fields(row, {"a": "s0", "b": None}, {"a": "s0", "b": None}, index, 4)
    if row["age"] is not None or row["map"]["b"]["age"] is not None:
        failures += fail(f"a map without a capture made the row's age known: {row}")
    hr._map_fields(row, {"a": "elsewhere"}, {"a": "elsewhere"}, index, 4)
    if row["age"] is not None:
        failures += fail(f"a capture outside the walk was given an age: {row}")
    return failures


def case_the_map_keep_puts_the_carried_map_back_whole_even_when_the_run_raises():
    import run  # noqa: PLC0415
    failures = 0
    root = tempfile.mkdtemp(prefix="history-keep-")
    TMP.append(root)
    directory = os.path.join(root, "map")
    os.makedirs(directory)
    with open(os.path.join(directory, "capture-commit"), "w") as handle:
        handle.write("s0\n")

    class Builds:
        reactor = False

        def __init__(self):
            self.run = run

        def map_dirs(self):
            return [directory]

    def recording():
        with open(os.path.join(directory, "capture-commit"), "w") as handle:
            handle.write("s1\n")
        with open(os.path.join(directory, "added"), "w") as handle:
            handle.write("x")
        raise RuntimeError("the build died")

    try:
        hr.MapKeep(Builds(), os.path.join(root, "scratch")).around(recording)
        failures += fail("the run's failure was swallowed")
    except RuntimeError:
        pass
    with open(os.path.join(directory, "capture-commit")) as handle:
        if handle.read().strip() != "s0":
            failures += fail("the carried map's capture was not restored")
    if os.path.exists(os.path.join(directory, "added")):
        failures += fail("a file of the full run's capture survived the restore")
    return failures


def case_a_carried_file_says_its_mode_and_buckets_its_pairs_by_age():
    failures = 0
    measured = {"outcome": hr.MEASURED, "selected_executions": 1, "full_executions": 4,
                "at_risk": [], "missed": [], "flaky": [], "failing_both": 0, "map": {}}
    rows = [{**measured, "age": age} for age in (1, 3, 12, None)]
    by_age = hr.sums(rows)["by_age"]
    if list(by_age) != ["1", "2-5", "11+", "unknown"] or any(
            b["measured"] != 1 for b in by_age.values()):
        failures += fail(f"the age buckets: {by_age}")
    if "by_age" in hr.sums([{k: v for k, v in measured.items() if k != "map"}]):
        failures += fail("a per-parent walk's sums have age buckets")
    directory = tempfile.mkdtemp(prefix="history-modes-")
    TMP.append(directory)
    rows = [{**r, "sha": f"c{i}", "parent": f"c{i - 1}"} for i, r in enumerate(rows, 1)]
    _shard(directory, "a", rows, map_mode=hr.CARRIED)
    _shard(directory, "b", rows, map_mode=hr.CARRIED)
    _shard(directory, "c", [{k: v for k, v in r.items() if k not in ("map", "age")} for r in rows])
    both = [{"project": "a", "shard": 1, "of": 1}, {"project": "b", "shard": 1, "of": 1}]
    merged = hr.merge(directory, both)
    if merged["map_mode"] != hr.CARRIED:
        failures += fail(f"two carried shards merged as {merged['map_mode']}")
    text = hr.page(merged)
    if not text.startswith("Map: carried.") or "| a | 2-5 | 1 | 1 / 4 | 75.0% | 0 of 0 |" \
            not in text:
        failures += fail(f"the carried page:\n{text}")
    if hr.merge(directory, [{"project": "c", "shard": 1, "of": 1}])["map_mode"] != hr.PER_PARENT:
        failures += fail("a shard without the key did not merge as per-parent")
    try:
        hr.merge(directory, [*both, {"project": "c", "shard": 1, "of": 1}])
        failures += fail("a merge mixed a carried walk with a per-parent one")
    except SystemExit:
        pass
    plain = hr.page(hr.merge(directory, [{"project": "c", "shard": 1, "of": 1}]))
    if "Map:" in plain or "By map age" in plain:
        failures += fail(f"a per-parent page changed:\n{plain}")
    return failures


def case_the_plan_carries_only_window_shards_and_never_an_isolated_map():
    import contextlib  # noqa: PLC0415
    import io  # noqa: PLC0415
    failures = 0
    entries = hr.plan(["commons-io"], "latest", tip=lambda url: "tip", carry=True)
    window = [e for e in entries if not e.get("red")]
    red = [e for e in entries if e.get("red")]
    if not window or any("--carry-map" not in e["args"] for e in window):
        failures += fail(f"a window shard was planned without --carry-map: {window}")
    if not red or any("--carry-map" in e["args"] for e in red):
        failures += fail(f"a red commit's shard carries the map: {red}")
    if any("--carry-map" in e["args"] for e in hr.plan(["moshi"], "latest", tip=lambda u: "tip")):
        failures += fail("a per-parent plan carries the map")
    for refused_plan in (lambda: hr.plan(["moshi"], "latest", {"moshi"}, tip=lambda u: "tip",
                                         carry=True),
                         lambda: hr.plan(["moshi"], "set", carry=True)):
        try:
            refused_plan()
            failures += fail("a carried plan with an isolated map or a set was not refused")
        except SystemExit:
            pass
    try:
        with contextlib.redirect_stderr(io.StringIO()):
            hr.main(["x.toml", "--out", "x.json", "--isolated", "--carry-map"])
        failures += fail("--isolated --carry-map was not refused")
    except SystemExit as refused:
        if refused.code != 2:
            failures += fail(f"--isolated --carry-map ended {refused.code}, not an argument error")
    directory = tempfile.mkdtemp(prefix="history-carried-plan-")
    TMP.append(directory)
    merged = hr.merge(directory, [{"project": "a", "shard": 1, "of": 1, "args": ["--carry-map"]}])
    if merged["map_mode"] != hr.CARRIED:
        failures += fail("a carried run whose every shard failed did not say it was carried")
    return failures


def case_a_project_reads_its_maps_captures_and_walks_carried_only_when_asked():
    failures = 0
    root = tempfile.mkdtemp(prefix="history-captures-")
    TMP.append(root)
    for name, text in (("a", "s0\n"), ("b", None), ("c", "")):
        os.makedirs(os.path.join(root, name))
        if text is not None:
            with open(os.path.join(root, name, "capture-commit"), "w") as handle:
                handle.write(text)
    builds = hr.Builds.__new__(hr.Builds)
    builds.map_dirs = lambda: [os.path.join(root, n) for n in ("a", "b", "c")]
    if builds.captures() != {"a": "s0", "b": None, "c": None}:
        failures += fail(f"the captures read: {builds.captures()}")

    class Fake:
        reactor, module = False, ""

        def __init__(self, *args, **kwargs):
            self.record = self.select = self.rerun_alone = self.explain = self.query = None

        def captures(self):
            return {}

    seen = []

    def fake_walk(pairs, **kwargs):
        seen.append(kwargs)
        return {}, []

    import run  # noqa: PLC0415
    saved = hr.Builds, hr.walk, run.plugin_commit
    hr.Builds, hr.walk, run.plugin_commit = Fake, fake_walk, lambda: "abc"
    try:
        files = [hr.replay_project({"name": "demo"}, root, pairs("c1"), 10, root, carry=carry)
                 for carry in (True, False)]
    finally:
        hr.Builds, hr.walk, run.plugin_commit = saved
    if [f["map_mode"] for f in files] != [hr.CARRIED, hr.PER_PARENT]:
        failures += fail(f"the files' modes: {[f['map_mode'] for f in files]}")
    if seen[0]["keep"] is None or seen[0]["captures"] is None \
            or seen[1]["keep"] is not None or seen[1]["captures"] is not None:
        failures += fail(f"the walk was not handed the carry only when asked: {seen}")
    return failures


def test_history_replay():
    failures = 0
    try:
        for name, case in sorted(globals().items()):
            if name.startswith("case_"):
                print(name)
                failures += case()
    finally:
        for directory in TMP:
            shutil.rmtree(directory, ignore_errors=True)
    assert failures == 0, f"{failures} check(s) failed"


if __name__ == "__main__":
    test_history_replay()
    print("ok")
