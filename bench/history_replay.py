"""Tests run and missed over consecutive real commits: a history replay that runs the tests.

`commit_replay.py` asks the selector about real commits without running a test, so it cannot say
what a commit ran or missed. This walks a window of a project's first-parent history commit by
commit, as a CI that refreshes its map on every merge would:

- at the parent of the window's first commit, a recording full run: the map, and that commit's
  truth;
- for each commit C after it: a selecting run against the map recorded at C's parent (its base is
  the parent as the harness staged it, so the staging commits are in no change set), then a
  recording full run at C, which is both C's ground truth and the map for C's child.

Test executions are the `testcase` entries of the JUnit XML reports each run wrote, each
parameterised or repeated invocation counted; skipped entries are counted apart. A failure at risk
is a test that failed in C's full run and passed, or did not exist, at the parent; it is missed when
the selecting run did not run it. Each missed test is re-run alone (its class, without the plugin)
at C up to three times, and one that passes is listed as flaky and not counted. Tests failing at
both the parent and C are counted apart, never as missed. A failure whose report name stands for
several runs of an inherited nested test is undetermined, in neither count, unless the runs settle
all of them. A failure at risk is also unchanged when C left its test class's source file alone:
selection always runs a test whose own class C changed or added, so only an unchanged one could be
missed.

`--window set` walks the entries of `bench/history-set.toml` (`history_set.py`) instead of a
project's window, each alone as a window of one commit, as a red commit is walked. Their rows carry
the entry's kind, and the page adds a table per kind, every kind named whether or not it measured a
pair. `--projects all` names every project with an active entry or a red commit. The list changes
between releases, so `page --against` compares a run with an earlier one over the entries both
measured, apart from the total.

A project file's `history_red` lists real commits known to fail a test they left unchanged, each
with why. Every run walks each of them as a window of one commit, beside the project's window, and
the page shows them apart: they are chosen because they fail, so they never join the sums.

`--carry-map` walks as a CI restoring a cached map does instead: the map recorded at the window's
first parent is carried through the shard, each selecting run against it as the previous selecting
run left it (a narrowed run leaves it as it was, one that runs in full refreshes it), its base the
map's capture commit, which is where the plugin widens a parent base to on a CI; passing it keeps a
Maven staging commit's edits out of the change set. Each commit's full run is the
same recording, its truth unchanged, run with the carried map set aside and put back after; a commit
without truth at its parent still runs its selecting run, so the map evolves as on CI. Each row
says how old its map was, the files say `map_mode`, and the page adds a table by map age. The age
starts again at each shard; `--isolated` and `--window set` are refused beside it.

Optimistic mode is a decision, not a run: before each selecting run, the explain task is asked with
`yoriwake.mode=optimistic`, and the tests it loosens are taken out of the safe selecting run's
executions. Where the mode itself runs every test, as for a changed class that tests loaded and none
executed, the pair counts as C's full run. With `--isolated`, a second map recorded
with a fresh test JVM per class walks beside the shared one: a second selecting run against it and a
second recording per commit.

A project file with `scope = "reactor"` (Maven only) runs the whole reactor's Surefire tests,
`mvn test` at the root with every module. Any other Maven project walks the module its sweep
measures, as the sweep's arms run it: `-pl <module> -am`, only the measured execution's tests.

Before any shard, `preflight` builds each Maven project once with the plugin (`mvn validate`) at the
commit its walk starts from; a project the plugin declines outright, or one the harness refuses to
walk, runs no shard and the merge names it as not measured.

Every commit of the window ends in one outcome: `measured`, or `excluded` with its reason:
`does-not-build` (C's full run failed for a reason other than tests, or a module walk's ran tests
other than the measured execution's or not that execution, or its POM names no coordinates),
`not-staged` (the harness
could not stage C), `parent-not-staged`, `parent-did-not-build` or `parent-timed-out` (no map and no truth at the
parent), `timed-out` (C's full run), `select-failed` (the selecting run failed for a non-test
reason), `up-to-date` (Gradle found the selecting run's test task UP-TO-DATE, so it ran no test) or
`budget` (the time budget ran out first). After an excluded commit the walk records again
at the next one, so every measured pair is one commit's change.

    python3 bench/history_replay.py bench/projects/jsoup-history.toml --shard 1/4 --out FILE
    python3 bench/history_replay.py plan --window full --projects jsoup-history moshi
    python3 bench/history_replay.py plan --window latest --projects moshi --carry-map
    python3 bench/history_replay.py plan --window set --projects jsoup-history moshi
    python3 bench/history_replay.py preflight --plan PLAN.json --logs DIR --out preflight.json \
        --shards shards.json
    python3 bench/history_replay.py merge DIR --plan PLAN.json --out history.json \
        [--preflight preflight.json]
    python3 bench/history_replay.py page history.json [--against RUN_ID=history.json]
"""

import argparse
import json
import math
import os
import re
import subprocess
import sys
import time
import tomllib
import xml.etree.ElementTree as ET
from collections import Counter

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import commit_replay  # noqa: E402
import history_set  # noqa: E402
import junit_xml  # noqa: E402
import maven_build  # noqa: E402
from process import STALLED  # noqa: E402
from progress import Progress  # noqa: E402

SCHEMA = "history-replay/v1"
MEASURED, EXCLUDED = "measured", "excluded"
EXCLUDED_REASONS = ("does-not-build", "not-staged", "parent-not-staged", "parent-did-not-build",
                    "parent-timed-out",
                    "timed-out", "select-failed", "up-to-date", "budget")
# The status of a `not_measured` entry: a failure, or a skip by design that never turns a run red.
NOT_MEASURED, BY_DESIGN = "not-measured", "by-design"
OK, BUILD_FAILED, TIMED_OUT = "ok", "build-failed", "timed-out"
# A module walk's run that measured something other than the measured execution; its detail says
# what.
INVALID = "invalid"
RERUNS = 3
PER_PARENT, CARRIED = "per-parent", "carried"
AGE_BUCKETS = (("1", 1, 1), ("2-5", 2, 5), ("6-10", 6, 10), ("11+", 11, math.inf))
DEFAULT_BUDGET_MINUTES = 300
# How many failing tests a row names; the counts are always whole.
NAMED = 50
# The corpus projects walk this many first-parent commits up to their pin.
CORPUS_COMMITS = 50
# A project file's `history_latest` lowers it for a project whose full run is far above the
# corpus's, so its walk costs about what the others' does.
LATEST_COMMITS = 20
# The history set walked by `--window set`.
SET_PATH = os.path.join(HERE, "history-set.toml")
# Seconds per pair on a runner: one recording full run plus one selecting run. Estimates from each
# project's full-run size until measured pairs replace them; they size shards, nothing else.
# The eight from bitwarden-android on walked first in 0.9's run, priced from 0.8.0's sweep: about 540
# seconds of setup and two full runs of its recorded suite. A project not named costs a flat 900.
PAIR_SECONDS = {"shenyu": 2700, "httpcomponents-client": 540, "commons-io": 540,
                "jsoup-history": 180, "moshi": 580, "resilience4j": 580, "grpc-java": 580,
                "grails-core": 1800, "bitwarden-android": 3800, "iceberg": 2200,
                "duckduckgo-android": 1900, "kafka": 1800, "anki-android": 1750, "kestra": 1600,
                "fineract": 1350, "armeria": 1230}
# What a second, isolated map adds per pair.
ISOLATED_PAIR_SECONDS = 720
# A Maven run of the whole reactor is stopped after this long and the commit filed `timed-out`.
REACTOR_TIMEOUT_SECONDS = 2 * 3600
# Blastradius's published figures over the same windows (its HISTORICAL_REPLAY_ANALYSIS.md): the
# window and its full-suite executions over 200 pairs.
BLASTRADIUS = {
    "shenyu": {"window": "69cd1d5..3a411e0", "pairs": 200, "full_executions": 527508},
    "httpcomponents-client": {"window": "ef34bfa..4dae8da", "pairs": 200,
                              "full_executions": 443593},
    "jsoup-history": {"window": "b62e362..9d2241f", "pairs": 200, "full_executions": 351882},
    "commons-io": {"window": "d403237..ffd9dda", "pairs": 200, "full_executions": 1178122},
}
CAVEATS = (
    "Real history rarely fails a test, so missed failures of few at risk is weak evidence on its "
    "own; the mutation sweep remains the recall figure.",
    "A recording run's failures stand for a plain run's.",
    "Optimistic mode is the explain task's decision on the same tree, not a run.",
    "A missed test re-run alone is its class run without the plugin, three times at most; one "
    "that fails at the commit only beside other classes passes alone and is filed flaky.",
    "Commits excluded are counted apart, never as measured.",
    "Unchanged tests at risk are those whose test class's source file the commit left alone; "
    "selection always runs a test whose own class changed, so only these could be missed.",
)
# The source files a test class may sit in, matched against a commit's changed paths.
TEST_SOURCE_SUFFIXES = (".java", ".kt", ".groovy", ".scala")


class Report:
    """What one run's JUnit XML says: executions per test key, failing keys, skipped entries, and
    the module directory each key's report sits in."""

    def __init__(self):
        self.counts, self.failures, self.skipped, self.modules = Counter(), Counter(), 0, {}

    @property
    def failed(self):
        return set(self.failures)

    @property
    def executions(self):
        return sum(self.counts.values())

    @property
    def ran(self):
        return set(self.counts)


class Arm:
    """One build: its status (`ok`, `build-failed`, `timed-out`), report and seconds. A selecting
    run's `records` are its decision records per map directory name, None for a missing one;
    `up_to_date` says Gradle skipped its test task as UP-TO-DATE; `declines` is what the plugin
    declined (`run.declines`) and `floor` its build-wide decline line, if any."""

    def __init__(self, status, report=None, seconds=None, detail=None, records=None,
                 up_to_date=False, declines=None, floor=None):
        self.status, self.report, self.seconds, self.detail = status, report or Report(), seconds, detail
        self.records, self.up_to_date, self.declines, self.floor = records, up_to_date, declines, floor


# What a report may not give back as the test's name holds it: read from an attribute, a raw tab is
# a space and a CRLF one line break. An id keeps both.
UNSTABLE_BREAK = re.compile(r"\r\n|[\x00-\x1f]")


def one_line(name):
    """A test's name with each control character as a space, so that a report's and an id's agree."""
    return UNSTABLE_BREAK.sub(" ", name)


def key(case):
    """A testcase's `(class, name)`, with any identity hash taken out, as `run.stable_name` does."""
    import run  # noqa: PLC0415
    return run.stable_name((case.get("classname") or "",
                            one_line(case.get("name") or "").removesuffix("()")))


def read_reports(paths, since, module_of=lambda path: ""):
    """A `Report` from the `TEST-*.xml` files among `paths` written at or after `since`."""
    report = Report()
    for path in paths:
        try:
            if os.path.getmtime(path) < since:
                continue
            root = ET.parse(path).getroot()
        except (OSError, ET.ParseError):
            continue
        for case in root.iter("testcase"):
            if junit_xml.left_out(case):
                continue
            if case.find("skipped") is not None:
                report.skipped += 1
                continue
            name = key(case)
            report.counts[name] += 1
            report.modules.setdefault(name, module_of(path))
            if case.find("failure") is not None or case.find("error") is not None:
                report.failures[name] += 1
    return report


def named(keys):
    return [f"{cls}::{name}" for cls, name in sorted(keys)]


def loosened_keys(explanations, selected):
    """What the optimistic explanations leave out of the selecting run `selected`: the set of its
    keys that go, and a count per key that loses only some of its runs, or may. A recorded id naming
    a method matches that method, one naming only a class matches every test of the class.

    A nested class's key may stand for several classes' runs, each with its own id. And an id from
    before JUnit 5.14.5 and 6.2 does not name the class that declares it: when the reports never
    name its own, its test is under one of the nested classes of its simple name."""
    import run  # noqa: PLC0415
    ran = selected.ran
    reported, nested = {cls for cls, _ in ran}, {}
    for cls in reported:
        if "$" in cls:
            nested.setdefault(cls.rpartition("$")[2], set()).add(cls)
    methods, classes, unclear = Counter(), set(), Counter()
    for explanation in explanations:
        for entry in explanation.get("loosened") or []:
            test = entry.get("test") if isinstance(entry, dict) else None
            cls = run.result_class(test or "")
            if not cls:
                continue
            names = {cls}
            if cls not in reported and run.RECORD_NESTED_SEGMENT.search(test):
                names = nested.get(cls.rpartition("$")[2], set())
            plain = run.record_plain_name(test)
            plain = plain and one_line(plain)
            keys = {(name, plain) for name in names} & ran
            if len(keys) > 1:
                unclear.update(keys)
            elif plain is not None:
                methods.update(keys)
            elif len(names) == 1 and names == {run.record_class(test)}:
                classes |= names
            else:
                # An inherited class's template or factory: which of its keys are its own is unsaid.
                unclear.update(k for k in ran if k[0] in names)
    gone = {k for k in ran if k[0] in classes}
    for key, count in methods.items():
        if "$" in key[0] and count < selected.counts[key]:
            unclear[key] += count
        else:
            gone.add(key)
    return gone, Counter({k: min(n, selected.counts[k]) for k, n in unclear.items() if k not in gone})


def changed_paths(checkout, parent, sha):
    """The paths the commit changed, added or deleted against its parent; None when git cannot
    tell."""
    out = subprocess.run(["git", "-C", checkout, "diff", "--name-only", "--no-renames", parent,
                          sha], capture_output=True, text=True)
    return set(out.stdout.split("\n")) - {""} if out.returncode == 0 else None


def class_changed(cls, paths):
    """Whether a test class's top-level source file is among `paths`: `a.b.Outer$Inner` is
    `a/b/Outer` with any test source suffix."""
    stem = cls.split("$")[0].replace(".", "/")
    return any(path == stem + suffix or path.endswith("/" + stem + suffix)
               for path in paths for suffix in TEST_SOURCE_SUFFIXES)


# The full runs the optimistic mode adds: only the windows it drops could have named their tests.
MODE_FULL_RUNS = frozenset({"no-coverage-for-changed", "startup-coverage"})
FULL_RUN, PARTLY_WIDENED, EXPLAINED_OTHERWISE = "full-run", "partly-widened", "explained-otherwise"
MAP_UNANSWERED, NO_RECORD, WHOLE_CLASSES = "map-unanswered", "no-record", "whole-classes"
# The verdicts the test JVM's filter gives whatever the mode, which the explanation does not know.
KEPT_IN_ANY_MODE = frozenset(f"included/{reason}" for reason in (
    "ALWAYS_RUN", "DECLARES_CHANGED_PATH", "ENGINE_RUNS_EVERYTHING", "CLASS_RUNS_WHOLE", "DEPENDED_ON"))
GRANULARITY_NOTE = "input.yoriwake.select.classGranularity"


def widening(explanations, records):
    """What the optimistic explanations make of a pair whose selecting run left `records` (None:
    not known): None when they only take tests out of that run; `FULL_RUN` when every map runs
    everything and the mode added some of it; else why there is no answer.

    - `MAP_UNANSWERED`: a map the selecting run narrowed has no explanation.
    - `NO_RECORD`: tests are loosened on a map that run left no record of, so it may have run whole.
    - `WHOLE_CLASSES`: tests are loosened where whole classes run, and no record says for which test.
    - `EXPLAINED_OTHERWISE`: the explanation runs everything for a reason that is not the mode's, as
      for a POM edit it judges by its path, on a map the selecting run narrowed.
    - `PARTLY_WIDENED`: another map narrowed, and no report says which tests the widened one adds."""
    if not explanations:
        return None
    notes = {name: (record or {}).get("notes") or {} for name, record in (records or {}).items()}
    outcomes = {name: note.get("outcome") for name, note in notes.items()}
    explained = {e.get("map") for e in explanations}
    if any(outcome == "narrowed" and name not in explained for name, outcome in outcomes.items()):
        return MAP_UNANSWERED
    loosened = {e.get("map") for e in explanations if e.get("loosened")}
    if records is not None and any(not notes.get(name) for name in loosened):
        return NO_RECORD
    if any(notes.get(name, {}).get(GRANULARITY_NOTE) == "true" for name in loosened):
        return WHOLE_CLASSES
    kinds = {e.get("map"): e.get("fullRunKind") for e in explanations if e.get("fullRun")}
    # A module the plugin declines leaves no record and runs whole in either mode.
    whole = {name for name, outcome in outcomes.items() if outcome not in (None, "narrowed")} | {
        name for name, kind in kinds.items()
        if kind not in MODE_FULL_RUNS and outcomes.get(name) is None}
    added = set(kinds) - whole
    if not added:
        return None
    if any(kinds[name] not in MODE_FULL_RUNS for name in added):
        return EXPLAINED_OTHERWISE
    return FULL_RUN if set(outcomes) | explained == added | whole else PARTLY_WIDENED


def confirmed(explanations, records):
    """The explanations without the loosened tests the optimistic run would run after all: every one
    on a map the selecting run ran whole, for what stopped it there stops the mode too, and each
    test the filter keeps in any mode."""
    result = []
    for explanation in explanations or []:
        record = (records or {}).get(explanation.get("map")) or {}
        kept = {test for test, verdict in record.get("decided") or [] if verdict in KEPT_IN_ANY_MODE}
        whole = (record.get("notes") or {}).get("outcome") not in (None, "narrowed")
        result.append({**explanation, "loosened": [] if whole else [
            entry for entry in explanation.get("loosened") or []
            if not isinstance(entry, dict) or entry.get("test") not in kept]})
    return result


def measure(selected, full, parent, rerun_alone, explanations=None, unanswered=None, changed=None,
            records=None):
    """A measured pair's fields from the selecting run, C's full run, the parent's full run and,
    when asked, the optimistic explanations (None: not asked; []: none answered, `unanswered`
    then saying why; `records`: the selecting run's decision records by map, see `widening`). With
    the commit's `changed` paths, the at-risk failures in test classes it left unchanged too.

    A report names an inherited nested test by the class that declares it, whichever classes ran
    it, so one key may stand for several tests (`shared`). Such a failure is undetermined, neither
    at risk nor failing before, unless the runs settle it for every test of the key."""
    # A nested class's key a run reported more than once: by several classes, or a repeated name.
    shared = {test for test in full.failed if "$" in test[0]
              and max(arm.counts[test] for arm in (full, parent, selected)) > 1}

    def settled(test):
        if test in parent.failed:
            # Old only when every test of the key failed at the parent, and none was added since.
            return (parent.failures[test] == parent.counts[test]
                    and full.counts[test] <= parent.counts[test])
        # New. Missed when the selecting run ran none of them, caught when it ran them all.
        return selected.counts[test] == 0 or selected.counts[test] >= full.counts[test]

    undetermined = {test for test in shared if not settled(test)}
    at_risk = full.failed - parent.failed - undetermined
    both = (full.failed & parent.failed) - undetermined
    missed = at_risk - selected.ran
    optimistic = None
    widened = widening(explanations, records)
    if explanations:
        explanations = confirmed(explanations, records)
    if widened not in (None, FULL_RUN):
        explanations = []
        unanswered = {"cause": widened, "cause_detail": None, "log": None}
    if widened == FULL_RUN:
        candidates = missed
    elif explanations:
        left_out, unclear = loosened_keys(explanations, selected)
        optimistic_ran = selected.ran - left_out
        candidates = at_risk - optimistic_ran
    else:
        candidates = missed
    # A shared key's class alone may run the declaring class's test and none of the others', so there
    # a re-run answers only when it ran as many of them as the full run.
    flaky = {test for test in candidates
             if rerun_alone(test, selected.modules.get(test) or full.modules.get(test),
                            *([full.counts[test]] if test in shared else []))}
    shared_flaky = flaky & missed
    missed -= flaky
    if widened == FULL_RUN:
        optimistic = {"executions": full.executions, "loosened": 0, "missed": [], "flaky": [],
                      "undetermined": [], "full_run": True}
    elif explanations:
        opt_missed = candidates - flaky
        opt_undetermined = at_risk & set(unclear) - candidates
        optimistic = {"executions": (selected.executions - sum(selected.counts[k] for k in left_out)
                                     - sum(unclear.values())),
                      "loosened": len(left_out) + len(unclear), "missed": named(opt_missed),
                      "flaky": named(flaky - shared_flaky), "undetermined": named(opt_undetermined)}
    elif explanations is not None:
        optimistic = {"unanswered": True, **(unanswered or {})}
    return {"selected_executions": selected.executions, "full_executions": full.executions,
            "full_skipped": full.skipped, "narrowed": selected.executions < full.executions,
            "failed_at_parent": len(parent.failed), "failed_at_commit": len(full.failed),
            "failed_at_commit_named": named(full.failed)[:NAMED],
            "at_risk": named(at_risk), "missed": named(missed), "flaky": named(shared_flaky),
            "failing_both": len(both), "undetermined": named(undetermined),
            "optimistic": optimistic,
            **({"at_risk_unchanged": named(t for t in at_risk if not class_changed(t[0], changed))}
               if changed is not None else {})}


def walk(pairs, *, prepare, record, select, rerun_alone, budget_seconds, explain=None,
         query=None, isolated=None, clock=time.monotonic, progress=None, changed=None,
         keep=None, captures=None):
    """`(initial, rows)`: the recording at the window's first parent and one row per pair, in
    order.

    `pairs` are `{"sha", "parent"}`, oldest first, each one's parent the one before it.
    `prepare(sha)` checks the commit out and stages it, returning the staged commit or None;
    `record()` and `select(base)` run the full recording and the selecting run as `Arm`s;
    `explain(base)` returns the optimistic explanations, or None or a dict of why (`cause`,
    `cause_detail`, `log`) when none answered;
    `query(base)`, asked after `explain`, returns `{"answers": {map directory name: answer}}`, or
    a dict of why (`cause`, `cause_detail`, `log`) when none answered; each measured row then
    compares each map's answer with what the selecting run included (`compare_queries`);
    `rerun_alone(test, module)` says whether a test passed in any of its lone re-runs; a third
    argument is how often a re-run must have reported it to answer.
    `isolated`, when given, is `{"record", "select"}` for the isolated map beside the shared one;
    its `select(base)` runs against that map and its `record()` re-records it at the commit.
    A commit starts only when the time spent so far plus the longest of the initial recording and
    every commit this walk has taken fits `budget_seconds`; the pairs left are excluded
    `budget`, so a commit the job's timeout would kill is never started.
    `progress(initial, rows)`, when given, is called after the initial recording and each row.
    `changed(pair)`, when given, returns the paths the commit changed (None: unknown), read before
    the commit is staged.
    `keep(action)`, when given, carries the map: once a recording succeeded, every later full run
    is `keep(record)`, which runs it with the map set aside and restores it after, so the map
    changes only where a selecting run changes it, as on a CI restoring a cached map. Each
    selecting run also runs where the parent has no truth, its row excluded as today.
    `captures()`, required with `keep`, returns `{map directory name: capture commit or None}`,
    read after each recording that becomes the map and each selecting run, for the row's `map`,
    `age` and base (`_carried_base`).
    """
    carried = keep is not None
    if carried and captures is None:
        raise ValueError("a carried walk reads its map's captures")
    started = clock()
    rows = []
    # `parent`: the commit last staged; `mapped`: a map to select against exists; `truth`: the
    # parent's full run, None with `reason` when it has none.
    parent, mapped, truth, reason = None, False, None, None
    index, read = {}, {}
    iso_ready = False
    staged = prepare(pairs[0]["parent"]) if pairs else None
    initial = {"sha": pairs[0]["parent"] if pairs else None}
    if pairs and staged is None:
        reason = "parent-not-staged"
        initial["status"] = "not-staged"
    elif pairs:
        full = record()
        initial.update(status=full.status, executions=full.report.executions,
                       seconds=full.seconds)
        _, truth, reason = _after(full, staged)
        parent, mapped, index[staged] = staged, full.status == OK, 0
        if mapped and carried:
            read = captures()
        if isolated is not None and mapped:
            iso_ready = isolated["record"]().status == OK
    if progress is not None:
        progress(initial, rows)
    longest = initial.get("seconds") or 0
    for step, pair in enumerate(pairs, 1):
        row = {"sha": pair["sha"], "parent": pair["parent"]}
        if clock() - started + longest >= budget_seconds:
            rows.append({**row, "outcome": EXCLUDED, "reason": "budget"})
            continue
        began = clock()
        paths = changed(pair) if changed is not None else None
        staged = prepare(pair["sha"])
        if staged is None:
            row.update(outcome=EXCLUDED, reason="not-staged")
            truth, reason, iso_ready = None, "parent-not-staged", False
            # A carried map stays as it was; a per-parent walk records again at the next commit.
            mapped = mapped and carried
        elif not mapped:
            full = record()
            row.update(outcome=EXCLUDED, reason=reason, full_status=full.status)
            _, truth, reason = _after(full, staged)
            parent, mapped, index[staged] = staged, full.status == OK, step
            if mapped and carried:
                read = captures()
            iso_ready = isolated is not None and mapped and isolated["record"]().status == OK
        elif truth is None:
            # Carried only: the map evolves as on CI, but the pair has no truth at its parent.
            index[staged] = step
            selected = select(_carried_base(row, read, parent))
            read = _map_fields(row, captures(), read, index, step)
            full = keep(record)
            row.update(outcome=EXCLUDED, reason=reason, full_status=full.status)
            row["seconds_by_run"] = {"select": selected.seconds, "full": full.seconds}
            _, truth, reason = _after(full, staged)
            parent = staged
        else:
            base = _carried_base(row, read, parent) if carried else parent
            index[staged] = step
            # Asked before the selecting run, on the map that run reads; [] when none answered.
            asked = explain(base) if explain is not None else None
            unanswered = asked if isinstance(asked, dict) else None
            explanations = None if explain is None else [] if unanswered else asked or []
            # Default mode, on the same map and base: what the selecting run is about to do.
            answered = query(base) if query is not None else None
            selected = select(base)
            if carried:
                read = _map_fields(row, captures(), read, index, step)
            full = keep(record) if carried else record()
            row["seconds_by_run"] = {"select": selected.seconds, "full": full.seconds}
            if full.status == TIMED_OUT:
                row.update(outcome=EXCLUDED, reason="timed-out")
            elif full.status != OK:
                row.update(outcome=EXCLUDED, reason="does-not-build", detail=full.detail)
            elif selected.status != OK:
                why = selected.detail if selected.status == INVALID else selected.status
                row.update(outcome=EXCLUDED, reason="select-failed", detail=why)
            elif selected.up_to_date:
                # No test ran, so its unrun tests are not skips by selection.
                kinds = sorted(set((selected.declines or {}).values()))
                row.update(outcome=EXCLUDED, reason="up-to-date",
                           detail="the selecting run's test task was UP-TO-DATE"
                           + (f", the plugin declined ({', '.join(kinds)})" if kinds else ""))
            else:
                row["outcome"] = MEASURED
                row.update(measure(selected.report, full.report, truth, rerun_alone,
                                   explanations, unanswered, paths, selected.records))
                row["forced"] = selected.detail
                row.update(cause_fields(selected.records, row["selected_executions"],
                                        row["full_executions"], selected.declines,
                                        selected.floor))
                if query is not None:
                    row["query"] = compare_queries(answered, selected.records, selected.declines)
            if isolated is not None and full.status == OK:
                row["isolated"] = _isolated(isolated, base, iso_ready, row, full, truth,
                                            rerun_alone)
                iso_ready = row["isolated"].get("recorded", False)
            _, truth, reason = _after(full, staged)
            parent = staged
            mapped = carried or full.status == OK
        row["seconds"] = round(clock() - began, 1)
        longest = max(longest, row["seconds"])
        rows.append(row)
        if progress is not None:
            progress(initial, rows)
        print(f"  {pair['sha'][:12]} {row['outcome']} {row.get('reason') or ''}"
              f"{_summary(row)}".rstrip(), flush=True)
    return initial, rows


def cause_fields(records, selected, full, declines=None, floor=None):
    """A measured row's `cause` and `cause_detail`, and `causes` per map for a reactor.

    A run the plugin declined writes no record by design, so with no record and a decline the
    cause is `declined:<kind>`, not `no-record`: the build-wide kind when the whole build was
    declined, else the kind most declined names carry. With records, each declined name joins
    `causes` and the row's cause stands."""
    import run  # noqa: PLC0415
    declines = declines or {}
    if declines and not any((records or {}).values()):
        if "*" in declines:
            kind, detail = declines["*"], floor or "the plugin declined the whole build"
        else:
            kind = Counter(declines.values()).most_common(1)[0][0]
            detail = f"{len(declines)} declined: {', '.join(declines)}"
        return {"cause": f"declined:{kind}", "cause_detail": detail[:300]}
    cause, per_map = run.narrowing_causes(records or {}, selected, full)
    fields = {"cause": cause["cause"], "cause_detail": cause["detail"]}
    named_declines = {name: {"cause": f"declined:{kind}", "detail": None}
                      for name, kind in declines.items() if name != "*"}
    if per_map is not None or named_declines:
        fields["causes"] = {**(per_map or {}), **named_declines}
    return fields


QUERY_FILE = "query.json"
QUERY_KINDS = ("full-run", "unannounced", "unannounced-tagged", "incomplete-unsaid", "not-run")
# Test ids kept per divergence kind on a row; its count stays whole.
QUERY_IDS = 20
# The selecting run's reason for including a test, as `decisions.tsv` writes it, and the answer's
# `alsoRuns` entries any one of which announces such a test; a test not in the map is announced
# only by its own class (`NOT_IN_MAP_BY`).
NOT_IN_MAP_BY = ("notInMapClasses", "changedTestClasses")
ANNOUNCED_BY = {"ALWAYS_RUN": ("alwaysRunPatterns", "tags"),
                "DECLARES_CHANGED_PATH": ("tags", "scopedDependsOn")}
# Reasons a tag can stand behind: an unfinished tag scan is filed apart from a silent answer.
TAGGED = ("ALWAYS_RUN", "DECLARES_CHANGED_PATH")
# Rounding to whole classes is announced only in the answer's `incompleteReasons`.
WHOLE_CLASS = ("CLASS_GRANULARITY", "CLASS_RUNS_WHOLE")
WHOLE_CLASS_REASON = "whole classes"
# So are the TestNG tests others depend on.
DEPENDED_ON = "DEPENDED_ON"
DEPENDED_ON_REASON = "TestNG tests a listed one depends on"
# A class template a Platform Suite hides the tests of is decided whole, by its class's own id. The
# query lists the tests the map holds, so it can neither list that id nor announce it.
HIDDEN_TEMPLATE = re.compile(r"/\[((fq-)?nested-)?class-template:[^/]*\]$")


# The id segments that name a test's class, as the product's `QueryAnswer.classOf` reads them.
CLASS_SEGMENTS = ("class", "runner", "spec")
SEGMENT = re.compile(r"\[([^:\]]+):([^\]]*)\]")


def class_of(test_id):
    """The binary name of the class an engine id names (`p.Outer$Inner`), or None: the engine's
    own row, which a decision record may carry, names no test."""
    found = None
    for kind, value in SEGMENT.findall(test_id):
        if kind in CLASS_SEGMENTS:
            found = value
        elif kind == "nested-class" and found is not None:
            found = f"{found}${value}"
        elif kind == "fq-nested-class" and found is not None:
            # Declared in a supertype: named by its binary name, and run under the class above it.
            found = f"{found}${value.rpartition('$')[2]}"
    return found


def _ids(tests):
    return {"count": len(tests), "tests": sorted(tests)[:QUERY_IDS]}


def compare_query(answer, record, declined=False):
    """One map's query answer against its selecting run: `answer` the map's `query.json` (None:
    none written), `record` the run's decision record (None: none), `declined` whether the plugin
    declined the run. `{"answer": "selected" | "everything" | "unanswered"}`, with `not_compared`
    when the run left nothing to compare against, else `kinds`: each divergence found (empty when
    the two agree), `full-run` naming what the run did, the others their tests' count and ids; and
    `not_discovered`, how many listed tests the run never decided (deleted or renamed at the
    commit), which is no divergence."""
    if answer is None:
        return {"answer": "unanswered"}
    said = "everything" if answer.get("run") == "everything" else "selected"
    if record is None and not declined:
        return {"answer": said, "not_compared": "no-decision-record"}
    ran = "declined" if record is None else (record.get("notes") or {}).get("outcome")
    if ran not in ("declined", "narrowed", "full-run"):
        # Parts that disagree, or a run that decided nothing: neither side to file it under.
        return {"answer": said, "not_compared": "outcome-unknown"}
    said_all, ran_all = said == "everything", ran != "narrowed"
    if said_all or ran_all:
        return {"answer": said, "kinds": {} if said_all == ran_all else {"full-run": {"run": ran}}}
    listed = {test.get("id") for test in answer.get("tests") or []} - {None}
    decided = {test: verdict.partition("/") for test, verdict in record.get("decided") or []
               if class_of(test) is not None}
    included = {test: why for test, (verdict, _, why) in decided.items() if verdict == "included"}
    also = answer.get("alsoRuns") or {}
    new_classes = {cls for key in NOT_IN_MAP_BY for cls in also.get(key) or []}
    whole = any(WHOLE_CLASS_REASON in why for why in answer.get("incompleteReasons") or [])
    depended_on = any(DEPENDED_ON_REASON in why for why in answer.get("incompleteReasons") or [])
    extra = [test for test, why in included.items() if test not in listed
             and not (why == "CLASS_RUNS_WHOLE" and HIDDEN_TEMPLATE.search(test))]
    found = {"unannounced": [], "unannounced-tagged": []}
    for test in extra:
        reason = included[test]
        if reason == "NOT_IN_MAP":
            announced = class_of(test) in new_classes
        elif reason in WHOLE_CLASS:
            announced = whole
        elif reason == DEPENDED_ON:
            announced = depended_on
        else:
            announced = any(also.get(k) for k in ANNOUNCED_BY.get(reason, ()))
        if announced:
            continue
        tagged = reason in TAGGED and also.get("tagScanIncomplete")
        found["unannounced-tagged" if tagged else "unannounced"].append(test)
    if answer.get("complete") is True:
        found["incomplete-unsaid"] = extra
    found["not-run"] = [test for test in listed if test in decided and test not in included]
    result = {"answer": said,
              "kinds": {kind: _ids(tests) for kind, tests in found.items() if tests}}
    undiscovered = sum(1 for test in listed if test not in decided)
    if undiscovered:
        result["not_discovered"] = undiscovered
    return result


def compare_queries(asked, records, declines=None):
    """A measured row's `query`: per map directory the comparison of its answer with the selecting
    run's record (`compare_query`), over every map either side names. A map with no record is
    declined when the plugin declined the whole build, or declined anything of a walk's one map
    (its declines are already the measured task's); in a reactor a module's decline says nothing
    of the others. When the ask answered nothing, its `cause`, `cause_detail` and `log` too."""
    answers = (asked or {}).get("answers") or {}
    records = records or {}
    names = sorted(set(answers) | set(records))
    declines = declines or {}
    declined = "*" in declines or (bool(declines) and len(names) == 1)
    result = {"maps": {name: compare_query(answers.get(name), records.get(name), declined)
                       for name in names}}
    if asked is None or "answers" not in asked:
        result.update({k: (asked or {}).get(k) for k in ("cause", "cause_detail", "log")})
        result["cause"] = result["cause"] or "no-answer"
    return result


def query_sums(rows):
    """Over measured rows that asked the query, per map: `pairs`, those `compared` and `agreeing`,
    `kinds` (pairs per divergence kind), `unanswered`, `not_compared`; `asks_unanswered`, the rows
    whose ask answered nothing, per cause."""
    asked = [row["query"] for row in rows if row.get("outcome") == MEASURED and row.get("query")]
    maps = [entry for query in asked for entry in query["maps"].values()]
    compared = [entry for entry in maps if "kinds" in entry]
    kinds = Counter(kind for entry in compared for kind in entry["kinds"])
    causes = Counter(query["cause"] for query in asked if query.get("cause"))
    return {"pairs": len(maps), "compared": len(compared),
            "agreeing": sum(1 for entry in compared if not entry["kinds"]),
            "kinds": {kind: kinds[kind] for kind in QUERY_KINDS if kinds[kind]},
            "unanswered": sum(1 for entry in maps if entry["answer"] == "unanswered"),
            "not_compared": sum(1 for entry in maps if "not_compared" in entry),
            "asks_unanswered": dict(sorted(causes.items(), key=lambda e: (-e[1], e[0])))}


def query_task(task_path):
    """`:m:test` as `:m:yoriwakeQueryTest`, the test task's own query."""
    return commit_replay.plugin_task("yoriwakeQuery", task_path)


def _carried_base(row, read, parent):
    """The base of a carried selecting run: the map's capture commit when every map read names
    the same one, else the parent as staged. On a CI the capture is an ancestor of the parent, so
    the plugin widens the parent to it; a Maven staging commit is no ancestor of the next one, so
    widening would reach the unstaged window commit and put the staging edits in the change set.
    The row says which (`base`)."""
    captures = set(read.values())
    if len(captures) == 1 and None not in captures:
        row["base"] = "capture"
        return captures.pop()
    row["base"] = "parent"
    return parent


def _map_fields(row, now, before, index, step):
    """Sets the row's `map`, per map directory its `capture` after the selecting run, `age`
    (window commits since that capture, 0 when the run refreshed it; None when the capture is not
    a commit of this walk) and `refreshed`; and its `age`, the oldest map the selecting run read,
    None when any is unknown: selection is only as narrow as that map allows. Returns `now`."""
    def age(capture):
        return None if index.get(capture) is None else step - index[capture]

    row["map"] = {name: {"capture": capture, "age": age(capture),
                         "refreshed": capture != before.get(name)}
                  for name, capture in sorted(now.items())}
    ages = [age(capture) for capture in before.values()]
    row["age"] = max(ages) if ages and None not in ages else None
    return now


def _after(full, staged):
    """The map, truth and next exclusion reason after a recording at `staged`."""
    if full.status == OK:
        return staged, full.report, None
    return None, None, "parent-timed-out" if full.status == TIMED_OUT else "parent-did-not-build"


def _isolated(isolated, base, ready, row, full, truth, rerun_alone):
    """The isolated map's selecting run at this commit, measured against the shared full run,
    then its recording here for the next commit. The shared row's fields are not touched."""
    result = {}
    if ready and row["outcome"] == MEASURED:
        selected = isolated["select"](base)
        if selected.status == OK:
            fields = measure(selected.report, full.report, truth, rerun_alone)
            result = {key: fields[key] for key in ("selected_executions", "narrowed", "missed",
                                                   "flaky", "undetermined")}
        else:
            result["select_status"] = selected.status
    result["recorded"] = isolated["record"]().status == OK
    return result


def forced(records):
    """Per map whose record says it did not narrow: its full-run kind (or refusal kind) and
    reason. None when none."""
    result = {}
    for name, record in (records or {}).items():
        notes = (record or {}).get("notes") or {}
        if notes and notes.get("outcome") != "narrowed":
            result[name] = {"outcome": notes.get("outcome"),
                            "kind": notes.get("refusal-kind") or notes.get("full-run-kind"),
                            "reason": (notes.get("full-run-reason") or "")[:300] or None}
    return result or None


def _summary(row):
    if row.get("outcome") != MEASURED:
        return ""
    return (f" selected {row['selected_executions']}/{row['full_executions']}, "
            f"missed {len(row['missed'])} of {len(row['at_risk'])} at risk")


def sums(rows):
    """A project's counts from its rows, with `sums` true when measured and excluded make up the
    drawn. Shares are over measured pairs only; the narrowed pairs' misses are counted apart."""
    measured = [row for row in rows if row.get("outcome") == MEASURED]
    excluded = Counter(row.get("reason") for row in rows if row.get("outcome") == EXCLUDED)
    narrowed = [row for row in measured if row.get("narrowed")]
    result = {"drawn": len(rows), "measured": len(measured), "narrowed": len(narrowed),
              "excluded": dict(sorted(excluded.items(), key=lambda e: (-e[1], str(e[0])))),
              "selected_executions": sum(r["selected_executions"] for r in measured),
              "full_executions": sum(r["full_executions"] for r in measured),
              "at_risk": sum(len(r["at_risk"]) for r in measured),
              "missed": sum(len(r["missed"]) for r in measured),
              "at_risk_narrowed": sum(len(r["at_risk"]) for r in narrowed),
              "missed_narrowed": sum(len(r["missed"]) for r in narrowed),
              "flaky": sum(len(r["flaky"]) for r in measured),
              "failing_both": sum(r["failing_both"] for r in measured),
              "undetermined": sum(len(r.get("undetermined") or []) for r in measured)}
    # A row written before the split was recorded makes the totals unknown, not smaller.
    known = all("at_risk_unchanged" in r for r in measured)
    result["at_risk_unchanged"] = (sum(len(r["at_risk_unchanged"]) for r in measured)
                                   if known else None)
    result["at_risk_unchanged_narrowed"] = (sum(len(r["at_risk_unchanged"]) for r in narrowed)
                                            if known else None)
    result["skipped_share"] = (round(1 - result["selected_executions"] / result["full_executions"], 4)
                               if result["full_executions"] else None)
    answered = [r for r in measured if (r.get("optimistic") or {}).get("executions") is not None]
    if any(r.get("optimistic") is not None for r in measured):
        unanswered = Counter(r["optimistic"].get("cause") or "unanswered" for r in measured
                             if (r.get("optimistic") or {}).get("unanswered"))
        result["optimistic"] = {
            "asked": sum(1 for r in measured if r.get("optimistic") is not None),
            "unanswered": dict(sorted(unanswered.items(), key=lambda e: (-e[1], e[0]))),
            "answered": len(answered),
            "full_runs": sum(bool(r["optimistic"].get("full_run")) for r in answered),
            "executions": sum(r["optimistic"]["executions"] for r in answered),
            "full_executions": sum(r["full_executions"] for r in answered),
            "missed": sum(len(r["optimistic"]["missed"]) for r in answered),
            "at_risk": sum(len(r["at_risk"]) for r in answered)}
    if any(r.get("query") is not None for r in measured):
        result["query"] = query_sums(rows)
    paired = [r for r in measured if "selected_executions" in (r.get("isolated") or {})]
    if any("isolated" in r for r in rows):
        result["isolated"] = {
            "measured": len(paired),
            "selected_executions": sum(r["isolated"]["selected_executions"] for r in paired),
            "full_executions": sum(r["full_executions"] for r in paired),
            "missed": sum(len(r["isolated"]["missed"]) for r in paired),
            "at_risk": sum(len(r["at_risk"]) for r in paired)}
    if any("map" in r for r in rows):
        result["by_age"] = {}
        for label, low, high in [*AGE_BUCKETS, ("unknown", None, None)]:
            aged = [r for r in measured if "map" in r and (
                r.get("age") is None if low is None
                else r.get("age") is not None and low <= r["age"] <= high)]
            if aged:
                result["by_age"][label] = {
                    "measured": len(aged),
                    "selected_executions": sum(r["selected_executions"] for r in aged),
                    "full_executions": sum(r["full_executions"] for r in aged),
                    "at_risk": sum(len(r["at_risk"]) for r in aged),
                    "missed": sum(len(r["missed"]) for r in aged)}
    result["sums"] = (result["measured"] + sum(excluded.values()) == result["drawn"]
                      and all(reason in EXCLUDED_REASONS for reason in excluded))
    return result


def window(checkout, to, start=None, commits=None):
    """`[{"sha", "parent"}]`, oldest first: the first-parent commits after `start` up to and
    including `to`, or the last `commits` of them up to `to`."""
    import revert  # noqa: PLC0415
    if start:
        shas = revert._git(checkout, "rev-list", "--first-parent", "--reverse",
                           f"{start}..{to}").stdout.split()
        if commits:
            shas = shas[-commits:]
    else:
        shas = list(reversed(revert._git(checkout, "rev-list", "--first-parent", "-n",
                                         str(commits or CORPUS_COMMITS), to).stdout.split()))
    pairs = []
    for sha in shas:
        parent = revert._git(checkout, "rev-parse", "--verify", "--quiet", f"{sha}^1").stdout.strip()
        if parent:
            pairs.append({"sha": sha, "parent": parent})
    return pairs


def parse_shard(text):
    index, _, count = (text or "1/1").partition("/")
    index, count = int(index), int(count or 1)
    if not 1 <= index <= count:
        raise ValueError(f"shard {text}: not i/n with 1 <= i <= n")
    return index, count


def shard_of(pairs, index, count):
    """The `index`-th of `count` runs of consecutive pairs, sizes differing by one at most."""
    size, extra = divmod(len(pairs), count)
    start = (index - 1) * size + min(index - 1, extra)
    return pairs[start:start + size + (1 if index <= extra else 0)]


# ---- builds -------------------------------------------------------------------------------------

def reactor(project):
    """Whether the project's file asks for the whole Maven reactor."""
    if project.get("scope") == "reactor":
        if not maven_build.is_maven(project):
            raise SystemExit(f"{project['name']}: scope = \"reactor\" is for Maven projects")
        return True
    return False


def failure_line(log):
    """The innermost cause a failed build's log gives: Gradle's last `>` line of its "What went
    wrong" block, else that block's first line; Maven's first `[ERROR]` line. 300 characters."""
    try:
        with open(log, encoding="utf-8", errors="replace") as handle:
            lines = [line.rstrip() for line in handle]
    except OSError:
        return None
    if "* What went wrong:" in lines:
        block = []
        for line in lines[lines.index("* What went wrong:") + 1:]:
            if not line.strip() or line.startswith("* "):
                break
            block.append(line.strip())
        causes = [line.lstrip("> ").strip() for line in block if line.startswith(">")]
        found = causes[-1] if causes else (block[0] if block else None)
    else:
        found = next((line[len("[ERROR]"):].strip() for line in lines
                      if line.startswith("[ERROR]") and line[len("[ERROR]"):].strip()), None)
    return found[:300] if found else None


def _task_up_to_date(log, task):
    """Whether the Gradle log reports `task` UP-TO-DATE."""
    marker = f"> Task {task if task.startswith(':') else ':' + task} UP-TO-DATE"
    try:
        with open(log, encoding="utf-8", errors="replace") as handle:
            return any(line.strip() == marker for line in handle)
    except OSError:
        return False


def log_declines(log):
    """`(declines, floor)` from a run's log: what the plugin declined (`run.declines`) and its
    build-wide decline line, None when it declined no whole build."""
    import run  # noqa: PLC0415
    declines = run.declines(log)
    floor = next((line for line in maven_build.plugin_lines(log) if line.startswith(
        f"[yoriwake] {maven_build.MAVEN_VERSION_TOKEN}: ")), None) if "*" in declines else None
    return declines, floor


def own_declines(declines, project):
    """The declines of a Gradle build that are the measured task's: its own, its project's, or the
    whole build's. Another project's decline (one with no host plugin, say) is printed in every
    build and says nothing about why the measured task wrote no record."""
    import run  # noqa: PLC0415
    module = project.get("module") or ""
    path = f":{module}" if module else ":"
    own = {"*", path, f"{path.rstrip(':')}:{run.test_task_name(project)}"}
    return {name: kind for name, kind in declines.items() if name in own}


def own_maven_declines(declines, measured):
    """The declines of a module walk's build that are the measured execution's or the whole
    build's: an upstream module's execution, built with its tests skipped, says nothing about why
    the measured one wrote no record."""
    return {name: kind for name, kind in declines.items() if name in ("*", measured)}


def _gradle_status(code, log):
    import run  # noqa: PLC0415
    if code == 0:
        return OK
    if code == STALLED:
        return TIMED_OUT
    try:
        with open(log, encoding="utf-8", errors="replace") as handle:
            blocks = run.FAILURE_BLOCK.findall(handle.read())
    except OSError:
        blocks = []
    tests_only = blocks and all("failing tests" in b or "tests completed" in b for b in blocks)
    return OK if tests_only else BUILD_FAILED


class Builds:
    """The runs of one project in one checkout, logged under `logs`."""

    def __init__(self, project, checkout, logs, isolated_map=False):
        import run  # noqa: PLC0415
        self.run, self.project, self.checkout, self.logs = run, project, checkout, logs
        self.maven = maven_build.is_maven(project)
        self.reactor = reactor(project)
        self.module = project.get("module") or ""
        # A Maven project not walked as a whole reactor walks its measured execution's module.
        self.execution = maven_build.Execution(project) if self.maven else None
        self.task = run.test_task_path(project)
        self.counter = 0
        # The reports of this commit's lone runs, per (class, module, attempt).
        self.alone = {}
        os.makedirs(logs, exist_ok=True)

    def _module_scoped(self):
        return self.maven and not self.reactor

    def _scope_args(self):
        """A module walk's `-pl <module> -am`: the module and what it depends on; nothing for a
        reactor or the root module."""
        return ["-pl", self.module, "-am"] if self._module_scoped() and self.module else []

    def _coordinates(self):
        """The measured module's `(groupId, artifactId)`, read at each run as a commit may change
        its POM; None when this commit's POM names none, which the run itself then reports."""
        try:
            return maven_build.coordinates(self.checkout, self.module)
        except SystemExit:
            return None

    def _measured_name(self):
        """How the plugin names the measured execution, None when its POM cannot say."""
        found = self._coordinates()
        return self.execution.name(found[1]) if found else None

    def _log(self, stem):
        self.counter += 1
        return os.path.join(self.logs, f"{self.counter:04d}-{stem}.log")

    # The reports a run may have written.
    def report_paths(self):
        if self.reactor:
            found = []
            for root, dirs, files in os.walk(self.checkout):
                dirs[:] = [d for d in dirs if d not in (".git", ".yoriwake", "node_modules")]
                if os.path.basename(root) == "surefire-reports" and \
                        os.path.basename(os.path.dirname(root)) == "target":
                    found += [os.path.join(root, f) for f in files
                              if f.startswith("TEST-") and f.endswith(".xml")]
            return found
        if self._module_scoped():
            directory = maven_build.reports_dir(self.checkout, self.module, self.execution.reports)
            try:
                return [os.path.join(directory, f) for f in os.listdir(directory)
                        if f.startswith("TEST-") and f.endswith(".xml")]
            except OSError:
                return []
        directory = os.path.join(self.checkout, self.run.module_path(self.run.module_dir(self.project)),
                                 self.run.build_dir(self.project), "test-results",
                                 self.run.test_task_name(self.project))
        try:
            return [os.path.join(directory, f) for f in os.listdir(directory) if f.endswith(".xml")]
        except OSError:
            return []

    def _module_of(self, path):
        relative = os.path.relpath(path, self.checkout).replace(os.sep, "/")
        if not self.reactor:
            return self.module
        # A report of the root module is `target/surefire-reports/...`: no `-pl` for it.
        head, found, _ = ("/" + relative).partition("/target/surefire-reports/")
        return head.lstrip("/") if found else ""

    def _maven(self, arguments, log, select=False, timeout=REACTOR_TIMEOUT_SECONDS):
        maven_build.remove_stale_resources(self.checkout)
        command = ([maven_build.executable(self.checkout, self.project), "-B", "--no-transfer-progress",
                    "-Dstyle.color=never", *arguments,
                    f"-D{maven_build.VERSION_PROPERTY}={self.run.MAVEN_PLUGIN_VERSION}",
                    *maven_build.GUEST_OFF, *maven_build.fork_cap_flags(self.run.fork_cap(self.project)),
                    *self.run.guest_flags(self.project)])
        env = self.run.ci_environment(["-Pyoriwake.select"] if select else [],
                                      maven_build.environment(self.project, self.run.find_jdk,
                                                             checkout=self.checkout))
        code, seconds = self.run.run(command, self.checkout, log, timeout=timeout,
                                     env=env)
        status = OK if code == 0 else TIMED_OUT if code == STALLED else BUILD_FAILED
        return status, seconds

    def _arm(self, stem, gradle_args, maven_args, select=False):
        log = self._log(stem)
        since = time.time()
        if self.maven:
            status, seconds = self._maven(maven_args, log, select)
        else:
            code, seconds = self.run.gradle(self.checkout, self.project, gradle_args, log)
            status = _gradle_status(code, log)
        report = read_reports(self.report_paths(), since, self._module_of)
        detail, records, up_to_date = None, None, False
        if status == OK and self._module_scoped():
            status, detail = self._invalid(log, select)
        if status == INVALID:
            return Arm(status, Report(), seconds, detail)
        if status == BUILD_FAILED:
            detail = os.path.basename(log)
        elif select:
            records = self.records(since)
            detail = forced(records)
            up_to_date = not self.maven and _task_up_to_date(log, self.task)
            declines, floor = log_declines(log)
            if self._module_scoped():
                declines = own_maven_declines(declines, self._measured_name())
            elif not self.maven:
                declines = own_declines(declines, self.project)
            return Arm(status, report, seconds, detail, records, up_to_date, declines, floor)
        return Arm(status, report, seconds, detail, records, up_to_date)

    def _invalid(self, log, select):
        """`(INVALID, why)` when a module walk's run measured something other than the measured
        execution, as the sweep refuses such an arm: another test execution ran (one bound to its
        own skip property ignores `-DskipTests`, and its reports may share the directory), or a
        full run's measured execution did not run. `(OK, None)` otherwise."""
        found = self._coordinates()
        if found is None:
            return INVALID, f"{self.module or 'the root'}'s POM names no coordinates"
        others = maven_build.other_tests_ran(log, found[1], self.execution)
        if others:
            return INVALID, f"tests of {', '.join(others)} ran beside the measured execution"
        if not select and not maven_build.execution_ran(log, found[1], self.execution):
            return INVALID, f"{self.execution.name(found[1])} did not run"
        return OK, None

    def map_dirs(self):
        if self.reactor:
            root = maven_build.maps_root(self.checkout)
            return [os.path.join(root, d) for d in (sorted(os.listdir(root))
                                                    if os.path.isdir(root) else [])]
        if self._module_scoped():
            found = self._coordinates()
            directory = found and maven_build.find_map(self.checkout, self.execution.key(*found))
            return [directory] if directory else []
        directory = self.run.find_map(self.checkout, self.module,
                                      self.run.test_task_name(self.project))
        return [directory] if directory else []

    def captures(self):
        """Per map directory name, the commit its `capture-commit` file names, None when absent."""
        result = {}
        for directory in self.map_dirs():
            try:
                with open(os.path.join(directory, "capture-commit"), encoding="utf-8") as handle:
                    result[os.path.basename(directory)] = handle.read().strip() or None
            except OSError:
                result[os.path.basename(directory)] = None
        return result

    def records(self, since):
        """Per map directory name, the decision record its selecting run wrote since `since`, or
        None when it wrote none."""
        return {os.path.basename(directory): self.run.read_decision_record(directory, since)
                for directory in self.map_dirs()}

    def _maven_test(self):
        """The Maven arguments that run the tests: every module's for a reactor; for a module walk
        the module and its upstream built with tests skipped, and only the measured execution's
        tests run (staged with `skipTests` false, `maven_build.stage`). A failing test is a
        result, not a failed build."""
        if self.reactor:
            return ["test", "-Dmaven.test.failure.ignore=true"]
        return [*self._scope_args(), self.execution.phase, "-DskipTests",
                "-Dmaven.test.failure.ignore=true"]

    def record(self, isolated=False):
        flags = [self.run.ISOLATED_CAPTURE_FLAG] if isolated else []
        return self._arm("record-isolated" if isolated else "record",
                         [*self.run.INIT_SCRIPT_ARGS, self.task, *flags, "--rerun-tasks",
                          "--continue", *self.run.TIMING_ARM_FLAGS],
                         [*(self._maven_test() if self.maven else []),
                          *(["-Dyoriwake.isolatedCapture"] if isolated else [])])

    def select(self, base, isolated=False):
        return self._arm("select-isolated" if isolated else "select",
                         [*self.run.INIT_SCRIPT_ARGS, self.task, "-Pyoriwake.select",
                          f"-Pyoriwake.base={base}", "--continue", *self.run.TIMING_ARM_FLAGS],
                         [*(self._maven_test() if self.maven else []), "-Dyoriwake.select",
                          f"-Dyoriwake.base={base}"], select=True)

    def _ask(self, stem, goal, gradle_task, flags):
        """Runs one ask of the map, Maven's `goal` or Gradle's `gradle_task(test task path)`, with
        `flags`; its status, log and the time it began."""
        log = self._log(stem)
        since = time.time()
        if self.maven:
            plugin = (f"{maven_build.PLUGIN_GROUP}:{maven_build.PLUGIN_ARTIFACT}:"
                      f"{self.run.MAVEN_PLUGIN_VERSION}:{goal}")
            # The map was recorded with the flag: without it the ask refuses on a changed
            # environment.
            status, _ = self._maven([*self._scope_args(), "test-compile", plugin,
                                     "-Dmaven.test.failure.ignore=true", *flags], log)
        else:
            code, _ = self.run.gradle(self.checkout, self.project,
                                      [*self.run.INIT_SCRIPT_ARGS, gradle_task(self.task),
                                       *(f"-P{flag[2:]}" for flag in flags),
                                       *self.run.TIMING_ARM_FLAGS], log)
            status = OK if code == 0 else TIMED_OUT if code == STALLED else BUILD_FAILED
        return status, log, since

    def _unanswered(self, status, log, failed, none):
        if status == OK:
            return {"cause": none, "cause_detail": None, "log": os.path.basename(log)}
        return {"cause": failed, "cause_detail": failure_line(log), "log": os.path.basename(log)}

    def explain(self, base):
        """The optimistic explanations written by this ask, each with its `map` directory's name,
        or, when none was, why:
        `{"cause": "explain-failed" | "no-explanation", "cause_detail", "log"}`."""
        status, log, since = self._ask("explain-optimistic", "explain",
                                       commit_replay.explain_task,
                                       [f"-Dyoriwake.base={base}", "-Dyoriwake.mode=optimistic"])
        found = [{**e, "map": os.path.basename(d)} for d in self.map_dirs()
                 if isinstance(e := commit_replay.read_explanation(
                     os.path.join(d, "explain.json"), since), dict)]
        if found:
            return found
        return self._unanswered(status, log, "explain-failed", "no-explanation")

    def query(self, base):
        """`{"answers": {map directory name: query.json}}` for the maps this default-mode ask
        answered, or, when it answered none, why: `{"cause": "query-failed" | "no-answer",
        "cause_detail", "log"}`."""
        status, log, since = self._ask("query", "query", query_task,
                                       [f"-Dyoriwake.base={base}"])
        found = {os.path.basename(d): commit_replay.read_explanation(
            os.path.join(d, QUERY_FILE), since) for d in self.map_dirs()}
        found = {name: answer for name, answer in found.items() if isinstance(answer, dict)}
        if found:
            return {"answers": found}
        return self._unanswered(status, log, "query-failed", "no-answer")

    def rerun_alone(self, test, module, runs=1):
        """Whether `test` passed in any of up to `RERUNS` runs of its class alone, without the
        plugin, among those that reported it at least `runs` times. A test the re-runs never report did not pass. Each run of a class answers every
        test of it, so a commit runs a class alone at most `RERUNS` times, however many of its
        tests were missed; staging the next commit clears `alone`."""
        for attempt in range(RERUNS):
            at = (test[0], module, attempt)
            if at not in self.alone:
                self.alone[at] = self._run_alone(test[0], module, attempt)
            if self.alone[at].counts[test] >= runs and test not in self.alone[at].failed:
                return True
        return False

    def _run_alone(self, cls, module, attempt):
        """The report of one run of a test class alone, without the plugin."""
        log = self._log(f"alone-{attempt + 1}")
        since = time.time()
        if self.reactor:
            self._maven((["-pl", module, "-am"] if module else [])
                        + ["test", f"-Dtest={cls}", "-Dsurefire.failIfNoSpecifiedTests=false",
                           # JaCoCo stays on: an argLine staged to start with `@{argLine}`
                           # needs the agent's to be defined.
                           f"-D{maven_build.ENABLED_PROPERTY}=false",
                           "-Dmaven.test.failure.ignore=true"], log)
        elif self.maven:
            self._maven([*self._scope_args(), self.execution.phase, "-DskipTests",
                         f"-D{self.execution.filter}={cls}", f"-D{self.execution.no_match}=false",
                         f"-D{maven_build.ENABLED_PROPERTY}=false",
                         "-Dmaven.test.failure.ignore=true"], log)
        else:
            self.run.gradle(self.checkout, self.project,
                            [self.task, "--tests", cls, *self.run.TIMING_ARM_FLAGS], log)
        return read_reports(self.report_paths(), since)


OWN_ARGLINE = re.compile(r"<argLine>(?![^<]*argLine\})")


def prepend_argline(checkout):
    """Puts `@{argLine} ` before each POM's own `<argLine>` that does not already name it, as a user
    adopting the plugin does: an argLine of the guest's own otherwise replaces the one the JaCoCo
    agent sets, and the plugin declines. Left for the staging commit to take in."""
    for root, dirs, files in os.walk(checkout):
        dirs[:] = [d for d in dirs if d not in (".git", "target", maven_build.MAPS_HOME)]
        if "pom.xml" not in files:
            continue
        path = os.path.join(root, "pom.xml")
        with open(path, encoding="utf-8") as handle:
            text = handle.read()
        staged = OWN_ARGLINE.sub("<argLine>@{argLine} ", text)
        if staged != text:
            with open(path, "w", encoding="utf-8") as handle:
                handle.write(staged)


class MapSwap:
    """Two maps in one map directory, the shared one in place between calls: the isolated one is
    swapped in for its own runs and out again after."""

    def __init__(self, builds, scratch):
        self.builds, self.scratch = builds, scratch
        self.saved = None

    def around(self, action):
        run = self.builds.run
        shared = _map_root(self.builds)
        if shared is None:
            return Arm(BUILD_FAILED, detail="no shared map to swap out")
        kept = run.backup_map(shared, self.scratch, "map-shared")
        if self.saved:
            run.restore_map(self.saved, shared)
        try:
            result = action()
            now = _map_root(self.builds)
            if now is not None:
                self.saved = run.backup_map(now, self.scratch, "map-isolated")
            return result
        finally:
            run.restore_map(kept, shared)

    def record(self):
        return self.around(lambda: self.builds.record(isolated=True))

    def select(self, base):
        return self.around(lambda: self.builds.select(base, isolated=True))


def _map_root(builds):
    """The map directory, or for a reactor the root of every execution's map: its maps move
    together."""
    if builds.reactor:
        root = maven_build.maps_root(builds.checkout)
        return root if os.path.isdir(root) else None
    found = builds.map_dirs()
    return found[0] if found else None


class MapKeep:
    """The carried map, set aside around a full run and put back whole after it, so the full
    run's recording never replaces it."""

    def __init__(self, builds, scratch):
        self.builds, self.scratch = builds, scratch

    def around(self, action):
        run = self.builds.run
        carried = _map_root(self.builds)
        if carried is None:
            return action()
        kept = run.backup_map(carried, self.scratch, "map-carried")
        try:
            return action()
        finally:
            run.restore_map(kept, carried)


def stage_commit(project, checkout, sha):
    """Checks `sha` out and stages it as every run of the walk is staged; the staged commit, or
    None when it could not be staged.

    A project's `drop_empty_sources` is the sweep's and is not applied here: the plugin's scope scan
    files a source that declares nothing as declaring nothing, so those files cannot widen the
    walk's scope, and a path a later commit removed or renamed would refuse every commit."""
    import run  # noqa: PLC0415
    try:
        run.checkout_commit(checkout, sha)
        if maven_build.is_maven(project):
            if project.get("prepend_argline"):
                prepend_argline(checkout)
            maven_build.stage(checkout, project)
    except (SystemExit, subprocess.CalledProcessError, OSError, ValueError,
            ET.ParseError) as refused:
        print(f"  {sha[:12]} could not be staged: {refused}", flush=True)
        return None
    return subprocess.run(["git", "-C", checkout, "rev-parse", "HEAD"], capture_output=True,
                          text=True, check=True).stdout.strip()


# ---- preflight ----------------------------------------------------------------------------------

ATTACHED, DECLINED, UNDECIDED, REFUSED = "attached", "declined", "undecided", "refused"
# The verdicts that take a project's shards out of the run.
TAKEN_OUT = (DECLINED, REFUSED)
# Wired executions are named at debug only; this one logger's debug tells "every execution
# declined" from "none named". Maven reads command-line properties before it sets up logging.
PREFLIGHT_DEBUG = ("-Dorg.slf4j.simpleLogger.log.io.github.zeuspizza.yoriwake.maven."
                   "YoriwakeLifecycle=debug")
# shenyu's whole reactor validates in about six minutes locally; one that hangs is undecided, and
# the job's other projects still get their turn.
PREFLIGHT_TIMEOUT_SECONDS = 15 * 60
SCOPE_LINE = re.compile(r"^\[yoriwake\] .+: scope ")


def preflight_verdict(log, status, measured=None):
    """`{verdict, kind, detail}` from a preflight build's log: `declined` when the plugin declined
    the whole build, or attached and declined every execution it named; `attached` when it attached
    and wired at least one; `undecided` otherwise, which takes nothing out (no plugin line means the
    plugin was not staged, not that it declined). With `measured`, a module walk's execution name,
    only that execution's lines count: an upstream module's say nothing about the measured one."""
    import run  # noqa: PLC0415
    declines, floor = log_declines(log)
    if "*" in declines:
        return {"verdict": DECLINED, "kind": declines["*"], "detail": (floor or "")[:300]}
    if measured is not None:
        declines = own_maven_declines(declines, measured)
    lines = maven_build.plugin_lines(log)
    attached = maven_build.attached(log)
    scoped = any(SCOPE_LINE.match(line) and (measured is None
                                              or line.startswith(f"[yoriwake] {measured}: "))
                 for line in lines)
    if attached and scoped:
        return {"verdict": ATTACHED, "kind": None, "detail": None}
    if attached and declines:
        kind = Counter(declines.values()).most_common(1)[0][0]
        first = next((line for line in lines if (found := run.DECLINE_LINE.match(line))
                      and found.group(1) in declines), "")
        return {"verdict": DECLINED, "kind": kind,
                "detail": f"{len(declines)} declined, none wired: {first}"[:300]}
    return {"verdict": UNDECIDED, "kind": None,
            "detail": f"{status}, {'attached, no execution named' if attached else 'no plugin line'}"}


def preflight(project, checkout, sha, logs):
    """One `mvn validate` of the project with the plugin at `sha`, staged as a shard stages it: the
    plugin decides every decline before anything compiles."""
    started = time.monotonic()
    builds = Builds(project, checkout, logs)
    log = os.path.join(logs, "preflight.log")
    result = {"project": project["name"], "sha": sha, "log": os.path.basename(log)}
    if stage_commit(project, checkout, sha) is None:
        result.update(verdict=UNDECIDED, kind=None, detail=f"{sha[:12]} could not be staged")
    else:
        module = builds._module_scoped()
        # A module whose POM names no coordinates cannot be walked: refused, not undecided.
        measured = (builds.execution.name(maven_build.coordinates(checkout, builds.module)[1])
                    if module else None)
        try:
            status, _ = builds._maven([*builds._scope_args(), "validate", PREFLIGHT_DEBUG], log,
                                      timeout=PREFLIGHT_TIMEOUT_SECONDS)
        except SystemExit as unprepared:
            # This job's environment (a JDK it lacks, say), not the project: its shards may walk.
            result.update(verdict=UNDECIDED, kind=None, detail=str(unprepared)[:300])
        else:
            result.update(preflight_verdict(log, status, measured))
    result["seconds"] = round(time.monotonic() - started, 1)
    return result


def start_of(checkout, args):
    """The commit a shard set's first shard records at: the parent of its window's first pair."""
    parser = argparse.ArgumentParser(add_help=False)
    parser.add_argument("--from", dest="start")
    parser.add_argument("--to")
    parser.add_argument("--commits", type=int)
    known, _ = parser.parse_known_args(args)
    pairs = window(checkout, known.to, known.start, known.commits)
    return pairs[0]["parent"] if pairs else None


def without_declined(planned, verdicts):
    """The planned shards less those of a project the preflight found declined or refused."""
    out = {v["project"] for v in verdicts if v.get("verdict") in TAKEN_OUT}
    return [entry for entry in planned if entry["project"] not in out]


def commit_lines(name, total, budget_minutes, **bar):
    """A walk's `progress` hook printing its counted lines: the initial recording's minutes, then
    the commits walked of `total`, against the budget."""
    counter = Progress(total, "commits", f"{name} walk, of a {budget_minutes:g} min budget", **bar)

    def hook(initial, rows):
        counter.step(len(rows))
    return hook


def replay_project(project, checkout, pairs, budget_minutes, logs, *, explain=True, query=True,
                   isolated=False, carry=False, publish=False, write=None):
    """The shard's file: the initial recording, its rows and their sums. `write(result)`, when
    given, receives it after every row, the pairs not yet walked filed `budget`, so a job stopped
    mid-shard still leaves a file whose sums hold."""
    import run  # noqa: PLC0415
    if publish:
        run.publish_plugin_under_test(maven=maven_build.is_maven(project))
    builds = Builds(project, checkout, logs, isolated_map=isolated)

    def prepare(sha):
        builds.alone.clear()
        return stage_commit(project, checkout, sha)

    swap = MapSwap(builds, os.path.join(logs, "maps")) if isolated else None
    keep = MapKeep(builds, os.path.join(logs, "maps")) if carry else None
    started = time.monotonic()

    def result(initial, rows):
        return {"schema": SCHEMA, "project": project["name"], "plugin_commit": run.plugin_commit(),
                "scope": "reactor" if builds.reactor else f"module {builds.module or '(root)'}",
                "first": pairs[0]["sha"] if pairs else None,
                "last": pairs[-1]["sha"] if pairs else None,
                "budget_minutes": budget_minutes, "isolated": isolated,
                "map_mode": CARRIED if carry else PER_PARENT,
                "seconds": round(time.monotonic() - started, 1), "initial": initial, "rows": rows,
                "sums": sums(rows)}

    counted = commit_lines(project["name"], len(pairs), budget_minutes)

    def progress(initial, rows):
        counted(initial, rows)
        if write is not None:
            write(result(initial, with_unwalked(pairs, rows)))

    initial, rows = walk(pairs, prepare=prepare, record=builds.record, select=builds.select,
                         rerun_alone=builds.rerun_alone, budget_seconds=budget_minutes * 60,
                         explain=builds.explain if explain else None,
                         query=builds.query if query else None,
                         isolated={"record": swap.record, "select": swap.select} if swap else None,
                         progress=progress,
                         changed=lambda pair: changed_paths(checkout, pair["parent"], pair["sha"]),
                         keep=keep.around if keep else None,
                         captures=builds.captures if keep else None)
    return result(initial, rows)


def with_unwalked(pairs, rows):
    """`rows` followed by the pairs not yet walked, each excluded `budget`."""
    return rows + [{"sha": p["sha"], "parent": p["parent"], "outcome": EXCLUDED, "reason": "budget"}
                   for p in pairs[len(rows):]]


# ---- plan, merge and page -----------------------------------------------------------------------

def load_project(path):
    with open(path, "rb") as handle:
        project = tomllib.load(handle)
    project.setdefault("name", os.path.splitext(os.path.basename(path))[0])
    return project


def default_tip(url):
    """The commit a remote's default branch is at, read once so every shard walks the same window."""
    out = subprocess.run(["git", "ls-remote", url, "HEAD"], capture_output=True, text=True,
                         check=True).stdout.split()
    if not out:
        raise SystemExit(f"{url}: ls-remote names no HEAD")
    return out[0]


def window_args(project, mode, tip=default_tip):
    """The CLI arguments naming a project's window: its own range in the full run, the latest
    commits of its default branch, resolved once, in the later releases' runs."""
    if mode == "latest":
        return ["--to", tip(project["url"]), "--commits",
                str(project.get("history_latest", LATEST_COMMITS))]
    if project.get("history_from") and project.get("history_to"):
        return ["--from", project["history_from"], "--to", project["history_to"]]
    return ["--to", project["commit"], "--commits", str(CORPUS_COMMITS)]


def pair_budget(name, isolated):
    """A project's seconds per pair and its shards' budget in minutes: the last pair started
    inside the budget still has to finish inside the six hours."""
    pair = PAIR_SECONDS.get(name, 900) + (ISOLATED_PAIR_SECONDS if name in isolated else 0)
    return pair, max(60, 340 - math.ceil(1.5 * pair / 60))


def set_version(path=SET_PATH):
    """The list's git blob id, so a figure says which set it is over; read from the file itself,
    since a shallow checkout knows no commit that last changed it."""
    out = subprocess.run(["git", "hash-object", path], capture_output=True, text=True, check=True)
    return out.stdout.strip()


def set_entries(name, project, isolated, set_path, version):
    """`window=set`: one shard per active entry of the list for this project, `set-<sha12>`,
    walking that commit alone against its first parent, with the entry's `kind` (and
    `outside_draw` for one added outside the draw)."""
    _, listed = history_set.load(set_path)
    _, budget = pair_budget(name, isolated)
    return [{"project": name, "shard": f"set-{e['commit'][:12]}", "of": 1, "kind": e["kind"],
             "set_version": version, "commit": e["commit"],
             **({"outside_draw": True} if e.get("outside_draw") else {}),
             "args": ["--from", f"{e['commit']}^1", "--to", e["commit"], "--shard", "1/1",
                      "--budget-minutes", str(budget)] + (["--isolated"] if name in isolated
                                                          else [])}
            for e in history_set.active(listed) if e["project"] == name]


def set_projects(projects_dir, set_path):
    """The projects a set run walks in full: every one with an active entry or a red commit."""
    _, listed = history_set.load(set_path)
    red = [name[:-len(".toml")] for name in os.listdir(projects_dir) if name.endswith(".toml")
           and load_project(os.path.join(projects_dir, name)).get("history_red")]
    return sorted({e["project"] for e in history_set.active(listed)} | set(red))


def plan(names, mode, isolated=(), projects_dir=os.path.join(HERE, "projects"), tip=default_tip,
         set_path=None, version=None, carry=False):
    """One entry per shard job: the project, its shard, the window's arguments and the budget.
    In `set` mode a project's entries are the list's (`set_entries`) instead of its window. Each
    of the project's `history_red` commits is one more entry in any mode, its window that one
    commit: shard `red-<sha12>`, with `red` and `why`; a Gradle project's also walks the isolated
    map, whatever `isolated` names, since it costs one pair. With `carry`, each window shard
    carries its map (`--carry-map`); a red commit or set entry is one commit, the same walk in
    either mode, and an isolated map does not carry, so `carry` refuses `isolated` and `set`.
    `names` of `["all"]` is every project a `set` run walks, and names nothing in another mode."""
    if carry and isolated:
        raise SystemExit("--carry-map does not walk an isolated map: name no --isolated project")
    if carry and mode == "set":
        raise SystemExit("--carry-map walks a window: a set entry is one commit, carried or not")
    if "all" in names and (mode != "set" or len(names) > 1):
        raise SystemExit("--projects all names the history set's projects: pass it alone, with "
                         "--window set")
    entries = []
    if mode == "set":
        set_path = set_path or SET_PATH
        if not os.path.isfile(set_path):
            raise SystemExit(f"{set_path}: no history set yet (bench/history_set.py pick drafts one)")
        version = version if version is not None else set_version(set_path)
        if list(names) == ["all"]:
            names = set_projects(projects_dir, set_path)
    for name in names:
        project = load_project(os.path.join(projects_dir, f"{name}.toml"))
        if mode == "set":
            entries += set_entries(name, project, isolated, set_path, version)
            entries += red_entries(name, project, isolated)
            continue
        args = window_args(project, mode, tip)
        commits = (int(args[args.index("--commits") + 1]) if "--commits" in args
                   else BLASTRADIUS.get(name, {}).get("pairs", CORPUS_COMMITS))
        pair, budget = pair_budget(name, isolated)
        # Each shard's pairs fit its budget after its own initial recording (about one pair).
        count = max(1, math.ceil(commits * pair / max(pair, budget * 60 - pair)))
        for index in range(1, count + 1):
            entry_args = [*args, "--shard", f"{index}/{count}", "--budget-minutes", str(budget)]
            if name in isolated:
                entry_args.append("--isolated")
            if carry:
                entry_args.append("--carry-map")
            entries.append({"project": name, "shard": index, "of": count, "args": entry_args})
        entries += red_entries(name, project, isolated)
    return entries


def red_entries(name, project, isolated):
    """One entry per `history_red` commit of the project, walking it alone."""
    _, budget = pair_budget(name, isolated)
    entries = []
    for red in project.get("history_red") or []:
        sha = red["commit"]
        entry_args = ["--from", f"{sha}^1", "--to", sha, "--shard", "1/1", "--budget-minutes",
                      str(budget)] + ([] if maven_build.is_maven(project) else ["--isolated"])
        entries.append({"project": name, "shard": f"red-{sha[:12]}", "of": 1, "red": sha,
                        "why": red.get("why"), "args": entry_args})
    return entries


def shard_file(name, index, count):
    return f"history-{name}-{index}of{count}.json"


def merge(directory, planned, preflight=None):
    """`history.json` from the shard files under `directory`: per project its rows in window order
    and their sums. A planned shard with no readable file is named missing, never counted zero, and
    so is a project whose every commit was excluded. Each arm that measured nothing is also an entry
    of `not_measured` (`not_measured_entries`), and so is a project the `preflight` verdicts found
    declined or refused, whose shards never ran and are not missing. A red commit's shard (`plan`)
    is filed under `red`, per project and commit, outside the window's rows and its continuity
    check; one that left no file or did not measure its commit is named missing. A set entry's
    shard (`window=set`) adds its rows with the entry's `kind`, outside the continuity check, since
    the list's commits are not consecutive; `set` names the list's version."""
    found = {}
    for root, _, files in os.walk(directory):
        for name in files:
            if name.startswith("history-") and name.endswith(".json"):
                found[name] = os.path.join(root, name)
    projects, missing, not_measured = {}, [], []
    taken_out = {v["project"]: v for v in preflight or [] if v.get("verdict") in TAKEN_OUT}
    for name, verdict in sorted(taken_out.items()):
        cause = (REFUSED if verdict["verdict"] == REFUSED
                 else f"declined:{verdict.get('kind')}")
        not_measured.append(_not_measured(name, "shared", cause, verdict.get("detail")))
    red, versions, set_projects = {}, set(), set()
    # The plan's mode, so a carried run whose every shard failed still says it was carried.
    modes = {CARRIED} if any("--carry-map" in (e.get("args") or []) for e in planned) else set()
    planned_kinds = Counter(OUTSIDE_DRAW if e.get("outside_draw") else e["kind"]
                            for e in planned if e.get("kind"))
    for entry in without_declined(planned, preflight or []):
        name = shard_file(entry["project"], entry["shard"], entry["of"])
        if entry.get("red"):
            _merge_red(entry, found.get(name), red, missing, not_measured)
            continue
        try:
            with open(found[name], encoding="utf-8") as handle:
                data = json.load(handle)
            if data.get("schema") != SCHEMA or data.get("project") != entry["project"]:
                raise ValueError(name)
        except (KeyError, OSError, ValueError):
            missing.append(f"{entry['project']} shard {entry['shard']} of {entry['of']}")
            not_measured.append(_not_measured(
                entry["project"], "shared", "shard-failed",
                f"shard {entry['shard']} of {entry['of']} left no readable file",
                f"{entry['shard']}/{entry['of']}"))
            continue
        modes.add(data.get("map_mode") or PER_PARENT)
        if len(modes) > 1:
            raise SystemExit(f"{name}: shards of both map modes ({', '.join(sorted(modes))}); "
                             "a merge never mixes a carried walk with a per-parent one")
        project = projects.setdefault(entry["project"], {"shards": {}, "plugin_commits": set()})
        if entry.get("kind"):
            versions.add(entry.get("set_version"))
            set_projects.add(entry["project"])
            walked = [row.get("sha") for row in data.get("rows") or []]
            if entry.get("commit") and walked != [entry["commit"]]:
                missing.append(f"{entry['project']} {entry['shard']}: walked {walked}, "
                               f"not {entry['commit'][:12]} alone")
            mark = {"kind": entry["kind"], **({"outside_draw": True}
                                              if entry.get("outside_draw") else {})}
            data = {**data, "rows": [{**row, **mark} for row in data.get("rows") or []]}
        project["shards"][entry["shard"]] = data
        project["plugin_commits"].add(data.get("plugin_commit"))
    result = {}
    for name, project in projects.items():
        shards = [project["shards"][i] for i in sorted(project["shards"], key=_shard_order)]
        rows = [row for shard in shards for row in shard.get("rows") or []]
        # Consecutive shards must continue one window: a row whose parent is not the row before
        # it means two shards walked different windows. Across a missing shard nothing is said.
        last, last_index = None, None
        for index in sorted(project["shards"], key=_shard_order):
            if not isinstance(index, int):
                continue
            shard_rows = project["shards"][index].get("rows") or []
            run_of = ([last] if last is not None and last_index == index - 1 else []) + shard_rows
            for before, after in zip(run_of, run_of[1:]):
                if after.get("parent") == before.get("sha"):
                    continue
                missing.append(f"{name}: {str(after.get('sha'))[:12]} does not follow "
                               f"{str(before.get('sha'))[:12]}")
            if shard_rows:
                last, last_index = shard_rows[-1], index
        not_measured += not_measured_entries(name, project["shards"])
        result[name] = {"scope": shards[0].get("scope"), "first": shards[0].get("first"),
                        "last": shards[-1].get("last"),
                        "plugin_commits": sorted(str(c) for c in project["plugin_commits"]),
                        "shards": sorted(project["shards"], key=_shard_order),
                        "initial": [shard.get("initial") for shard in shards],
                        "sums": sums(rows), "rows": rows,
                        "blastradius": None if name in set_projects else BLASTRADIUS.get(name)}
        # A project that measured nothing is named, or its row of dashes passes for a result.
        if rows and not result[name]["sums"]["measured"]:
            missing.append(f"{name}: none of its {len(rows)} commits measured")
    merged = {"schema": SCHEMA, "map_mode": modes.pop() if modes else PER_PARENT,
              "projects": dict(sorted(result.items())),
              "red": dict(sorted(red.items())), "missing": missing,
              "not_measured": not_measured, "caveats": list(CAVEATS)}
    if planned_kinds:
        merged["set"] = {"versions": sorted(str(v) for v in versions),
                         "planned": dict(planned_kinds)}
    return merged


def _shard_order(shard):
    """A window's shards by number, then a set's entries by name."""
    return (isinstance(shard, str), shard if isinstance(shard, str) else int(shard))


def _merge_red(entry, path, red, missing, not_measured):
    """Files one red commit's shard under `red[project][sha]`, or names why it measured nothing."""
    project, sha = entry["project"], entry["red"]
    try:
        with open(path or "", encoding="utf-8") as handle:
            data = json.load(handle)
        if data.get("schema") != SCHEMA or data.get("project") != project:
            raise ValueError(path)
    except (OSError, ValueError):
        missing.append(f"{project} red {sha[:12]}: no readable file")
        not_measured.append(_not_measured(project, "red", "shard-failed",
                                          f"red commit {sha[:12]} left no readable file"))
        return
    row = next((r for r in data.get("rows") or [] if r.get("sha") == sha), {})
    if row.get("outcome") != MEASURED:
        reason = row.get("reason") or "not-walked"
        missing.append(f"{project} red {sha[:12]}: excluded {reason}")
        not_measured.append(_not_measured(project, "red", reason,
                                          f"{sha[:12]}: {row.get('detail') or reason}"))
    else:
        # Its isolated or optimistic arm that measured nothing is named as a window's is.
        for arm in not_measured_entries(project, {1: {**data, "rows": [row]}}):
            not_measured.append({**arm, "slice": f"red {sha[:12]}"})
        if not row.get("at_risk_unchanged"):
            # Listed because it fails a test it left unchanged; one that no longer does is stale.
            missing.append(f"{project} red {sha[:12]}: no unchanged test failed")
            not_measured.append(_not_measured(project, "red", "not-red",
                                              f"{sha[:12]}: no test it left unchanged failed"))
    red.setdefault(project, {})[sha] = {"why": entry.get("why"),
                                        "plugin_commit": data.get("plugin_commit"), "row": row}


def _not_measured(project, arm, cause, detail, slice_=None, status=NOT_MEASURED):
    return {"project": project, "arm": arm, "slice": slice_, "status": status, "cause": cause,
            "cause_detail": (detail or "")[:300] or None}


def _most_common(causes):
    return sorted(causes.items(), key=lambda e: (-e[1], e[0]))[0][0]


def not_measured_entries(name, shards):
    """The arms of one project's shards that measured nothing: the shared walk when no commit
    measured (cause: its most common exclusion), the isolated walk of an isolated shard set when
    no pair measured (cause: the shared walk's, or why its selecting runs gave nothing), and each
    commit whose selecting run Gradle found UP-TO-DATE; and the optimistic ask when it answered
    no measured pair."""
    entries = []
    rows = [row for index in sorted(shards) for row in shards[index].get("rows") or []]
    measured = [row for row in rows if row.get("outcome") == MEASURED]
    excluded = Counter(row.get("reason") for row in rows if row.get("outcome") == EXCLUDED)
    shared_cause = None
    if rows and not measured:
        shared_cause = _most_common(excluded)
        entries.append(_not_measured(name, "shared", shared_cause,
                                     f"none of its {len(rows)} commits measured: "
                                     + ", ".join(f"{n} {why}" for why, n in excluded.items())))
    if any(shard.get("isolated") for shard in shards.values()) \
            and not any("selected_executions" in (row.get("isolated") or {}) for row in measured):
        if shared_cause is not None or not rows:
            cause, detail = shared_cause or "shard-failed", "the shared walk measured no pair"
        else:
            causes = Counter(f"select-{(row.get('isolated') or {})['select_status']}"
                             if (row.get("isolated") or {}).get("select_status")
                             else "map-not-recorded" for row in measured)
            cause = _most_common(causes)
            detail = (f"none of its {len(measured)} measured pairs measured on the isolated map: "
                      + ", ".join(f"{n} {why}" for why, n in causes.items()))
        entries.append(_not_measured(name, "isolated", cause, detail))
    asked = [row for row in measured if row.get("optimistic") is not None]
    if asked and not any((row.get("optimistic") or {}).get("executions") is not None
                         for row in asked):
        causes = Counter(row["optimistic"].get("cause") or "unanswered" for row in asked)
        entries.append(_not_measured(
            name, "optimistic", _most_common(causes),
            f"none of its {len(asked)} asks answered: "
            + ", ".join(f"{n} {why}" for why, n in causes.items())))
    for index in sorted(shards):
        for row in shards[index].get("rows") or []:
            if row.get("reason") == "up-to-date":
                entries.append(_not_measured(
                    name, "shared", "up-to-date",
                    f"{str(row.get('sha'))[:12]}: {row.get('detail') or 'no test ran'}",
                    f"{index}/{shards[index].get('of', '?')}"))
    return entries


def failed(entries):
    """The `not_measured` entries that turn a run red."""
    return [e for e in entries or [] if e.get("status") != BY_DESIGN]


def _share(selected, full):
    return f"{selected:,} / {full:,}" if full else "-"


def cause_lines(projects):
    """The table of why measured pairs did not narrow, per project and cause; a row written
    before causes were recorded counts as `unrecorded`."""
    lines = []
    for name, project in projects.items():
        causes = Counter(row.get("cause") or "unrecorded" for row in project.get("rows") or []
                         if row.get("outcome") == MEASURED)
        causes.pop("narrowed", None)
        lines += [f"| {name} | `{cause}` | {count} |"
                  for cause, count in sorted(causes.items(), key=lambda e: (-e[1], e[0]))]
    if not lines:
        return []
    return ["", "### Why pairs did not narrow", "", "| Project | Cause | Pairs |", "|---|---|---:|",
            *lines]


def query_lines(projects):
    """The "Query against the run" table, one row per project whose walk asked the query, and a
    line per map whose answer and selecting run diverged, for the release check to triage."""
    rows, diverged = [], []
    for name, project in projects.items():
        q = project["sums"].get("query")
        if not q:
            continue
        unanswered = str(q["unanswered"]) + "".join(
            f", {n} `{why}`" for why, n in q["asks_unanswered"].items())
        rows.append(f"| {name} | {q['pairs']} | {q['agreeing']} of {q['compared']} | "
                    + " | ".join(str(q["kinds"].get(kind, 0)) for kind in QUERY_KINDS)
                    + f" | {unanswered} | {q['not_compared']} |")
        for row in project.get("rows") or []:
            for map_name, entry in ((row.get("query") or {}).get("maps") or {}).items():
                if row.get("outcome") == MEASURED and entry.get("kinds"):
                    kinds = ", ".join(
                        f"`{kind}` {found['run'] if kind == 'full-run' else found['count']}"
                        for kind, found in entry["kinds"].items())
                    diverged.append(f"- {name} {row['sha'][:12]} `{map_name}`: {kinds}")
    if not rows:
        return []
    return ["", "### Query against the run", "",
            "Each pair is one map's default-mode query answer, asked before the selecting run, "
            "against what that run included.", "",
            "| Project | Pairs | Agreeing (of compared) | "
            + " | ".join(f"`{kind}`" for kind in QUERY_KINDS) + " | Unanswered | Not compared |",
            "|---|--:|--:|" + "--:|" * len(QUERY_KINDS) + "--:|--:|", *rows, *diverged]


def not_measured_lines(merged):
    """The "Not measured" section, one line per project and arm, skips by design left off; and the
    shards that walked different windows, which are no arm's."""
    entries = failed(merged.get("not_measured"))
    lines = []
    if entries:
        lines += ["", f"### Not measured ({len(entries)})", ""]
        for e in entries:
            where = f" {e['slice']}" if e.get("slice") else ""
            detail = f": {e['cause_detail']}" if e.get("cause_detail") else ""
            lines.append(f"- {e['project']} {e['arm']}{where}: `{e['cause']}`{detail}")
    breaks = [m for m in merged.get("missing") or [] if "does not follow" in m]
    if breaks:
        lines += ["", f"Shards that walked different windows: {'; '.join(breaks)}."]
    return lines


def _unchanged(s):
    """A sums' unchanged tests at risk and those on narrowed pairs; `-` when a row predates them."""
    if s.get("at_risk_unchanged") is None:
        return "-"
    return f"{s['at_risk_unchanged']} ({s['at_risk_unchanged_narrowed']})"


def red_lines(red):
    """The "Red commits" table: each listed commit's one-commit walk, kept out of the sums."""
    lines = []
    for name, commits in (red or {}).items():
        for sha, entry in commits.items():
            row = entry.get("row") or {}
            if row.get("outcome") == MEASURED:
                isolated = row.get("isolated") or {}
                unchanged = row.get("at_risk_unchanged")
                counts = (f"{len(row['at_risk'])} | "
                          f"{'-' if unchanged is None else len(unchanged)} | "
                          f"{'yes' if row.get('narrowed') else 'no'} | {len(row['missed'])} | "
                          + (str(len(isolated['missed'])) if "missed" in isolated else "-"))
                outcome = MEASURED
            else:
                counts = "- | - | - | - | -"
                outcome = f"{row.get('outcome') or 'not walked'} {row.get('reason') or ''}".strip()
            why = entry.get("why") or ""
            lines.append(f"| {name} | {sha[:12]} | {outcome} | {counts} | {why} |")
    if not lines:
        return []
    return ["", "### Red commits", "",
            "Each row is one commit walked alone, listed because it fails a test it left "
            "unchanged; none is in the sums above.", "",
            "| Project | Commit | Outcome | At risk | Unchanged | Narrowed | Missed "
            "| Isolated map: missed | Why listed |", "|---|---|---|---:|---:|---|---:|---:|---|",
            *lines]


# The per-kind table's row for entries added outside the draw.
OUTSIDE_DRAW = "added outside the draw"


def kind_lines(merged):
    """The history set's table, one row per kind in the list's order and then the total: every
    kind named, one with no measured pair said so with its exclusions; a kind with nothing at risk
    says its misses are not measurable rather than 0 of 0. Entries added outside the draw were
    chosen for a past outcome, so they are one row of their own, in no kind and not in the
    total."""
    rows = [row for p in merged["projects"].values() for row in p.get("rows") or []
            if row.get("kind")]
    if not rows:
        return []
    versions = ", ".join(v[:12] for v in (merged.get("set") or {}).get("versions") or []) or "-"
    lines = ["## Tests run and missed per kind of change", "",
             f"Over `bench/history-set.toml`, blob {versions}; each pair walked alone.", "",
             "| Kind | Pairs measured (excluded, why) | Narrowed | Test executions selected / full "
             "| Skipped | Missed failures (of at risk) |", "|---|---|--:|--:|--:|---|"]
    planned = (merged.get("set") or {}).get("planned", {})
    outside = [r for r in rows if r.get("outside_draw")]
    drawn = [r for r in rows if not r.get("outside_draw")]
    for kind in (*history_set.KINDS, "total", OUTSIDE_DRAW):
        if kind == OUTSIDE_DRAW and not outside and not planned.get(kind):
            continue
        s = sums(drawn if kind == "total" else outside if kind == OUTSIDE_DRAW
                 else [r for r in drawn if r["kind"] == kind])
        excluded = ", ".join(f"{n} {why}" for why, n in s["excluded"].items())
        pairs = f"{s['measured']} of {s['drawn']} ({excluded})" if excluded else str(s["measured"])
        if not s["measured"]:
            count = planned.get(kind, 0)
            why = [excluded] if excluded else []
            if kind != "total" and count > s["drawn"]:
                why.append(f"{count - s['drawn']} planned left no row")
            if kind != "total" and not count:
                why.append("no entry in this run")
            lines.append(f"| {kind} | none measured ({'; '.join(why)}) | - | - | - | - |")
            continue
        skipped = f"{s['skipped_share']:.1%}" if s["skipped_share"] is not None else "-"
        missed = (f"{s['missed']} of {s['at_risk']}" if s["at_risk"]
                  else "not measurable (none at risk)")
        lines.append(f"| {kind} | {pairs} | {s['narrowed']} | "
                     f"{_share(s['selected_executions'], s['full_executions'])} | {skipped} | "
                     f"{missed} |")
    return lines + [""]


def _drawn_rows(merged):
    """The history set's drawn entries a run walked, `{(project, sha): row}`."""
    return {(name, row["sha"]): row for name, p in merged["projects"].items()
            for row in p.get("rows") or [] if row.get("kind") and not row.get("outside_draw")}


def against_lines(merged, earlier, run_id):
    """This set run beside an earlier one over the drawn entries both measured: an entry only one of
    them walked is in neither column, and one either excluded is named and left out of both."""
    now, then = _drawn_rows(merged), _drawn_rows(earlier)
    both = [key for key in now if key in then]
    lines = [f"## Against run {run_id}", ""]
    out = [key for key in both if {now[key]["outcome"], then[key]["outcome"]} != {MEASURED}]
    kept = [key for key in both if key not in out]
    left = [f"- {name} {sha[:12]}: left out, excluded in "
            + " and ".join(f"{label} ({row.get('reason')})" for label, row in
                           (("that run", then[name, sha]), ("this one", now[name, sha]))
                           if row["outcome"] != MEASURED) for name, sha in out]
    if not kept:
        return [*lines, "No entry was measured in both runs.", *left, ""]
    lines += [f"Over the {len(kept)} entries of the set both runs measured, of {len(now)} walked "
              f"here. The totals of two runs are over different entries and are not compared.", "",
              "| Run | Test executions selected / full | Skipped | Missed failures (of at risk) |",
              "|---|--:|--:|--:|"]
    for label, rows in ((f"run {run_id}", then), ("this run", now)):
        s = sums([rows[key] for key in kept])
        skipped = f"{s['skipped_share']:.1%}" if s["skipped_share"] is not None else "-"
        lines.append(f"| {label} | {_share(s['selected_executions'], s['full_executions'])} | "
                     f"{skipped} | {s['missed']} of {s['at_risk']} |")
    changed = [f"- {name} {sha[:12]} ({now[name, sha]['kind']}): selected "
               f"{then[name, sha]['selected_executions']:,} before, "
               f"{now[name, sha]['selected_executions']:,} now" for name, sha in kept
               if then[name, sha]["selected_executions"] != now[name, sha]["selected_executions"]]
    return [*lines, "", *(changed or ["No entry selected another number of tests."]), *left, ""]


def page(merged, against=None):
    """The run page: in a set run the table per kind first, then `against`, an earlier run's
    `(id, merged file)`, beside it; one row per project, Blastradius's published figures beside its
    four."""
    carried = ([f"Map: carried. Each shard records one map at its first commit's parent and selects "
                "every later commit against it, as a CI restoring a cached map does; only a "
                "selecting run that runs in full refreshes it, and its age starts again at each "
                "shard.", ""] if merged.get("map_mode") == CARRIED else [])
    lines = [*carried, *kind_lines(merged),
             *(against_lines(merged, against[1], against[0]) if against else []),
             "## Tests run and missed over consecutive real commits", "",
             "| Project | Commit range | Commits (excluded, why) | Test executions selected / full "
             "| Skipped | Missed failures (of at risk) | Narrowed pairs: missed (of at risk) "
             "| Unchanged tests at risk (narrowed) |",
             "|---|---|---|---|---|---|---|---|"]
    for name, project in merged["projects"].items():
        s = project["sums"]
        excluded = ", ".join(f"{n} {why}" for why, n in s["excluded"].items()) or "none"
        skipped = f"{s['skipped_share']:.1%}" if s["skipped_share"] is not None else "-"
        span = f"{(project['first'] or '')[:7]}..{(project['last'] or '')[:7]}"
        lines.append(f"| {name} | {span} | {s['drawn']} ({excluded}) | "
                     f"{_share(s['selected_executions'], s['full_executions'])} | {skipped} | "
                     f"{s['missed']} of {s['at_risk']} | {s['missed_narrowed']} of "
                     f"{s['at_risk_narrowed']} | {_unchanged(s)} |")
        theirs = project.get("blastradius")
        if theirs:
            lines.append(f"| {name}, Blastradius (published) | {theirs['window']} | "
                         f"{theirs['pairs']} | - / {theirs['full_executions']:,} | | | | |")
    unclear = {name: p["sums"].get("undetermined") for name, p in merged["projects"].items()}
    if any(unclear.values()):
        lines += ["", "Failures the reports cannot tell apart, in neither count: "
                  + ", ".join(f"{name} {n}" for name, n in unclear.items() if n)
                  + ". A report names a nested test that several classes inherit by the class that "
                    "declares it, so one name stands for all of them."]
    lines += red_lines(merged.get("red"))
    extra = [(n, p["sums"]) for n, p in merged["projects"].items()
             if "optimistic" in p["sums"] or "isolated" in p["sums"]]
    if extra:
        lines += ["", "| Project | Arm | Pairs | Test executions selected / full "
                      "| Missed failures (of at risk) |", "|---|---|---|---|---|"]
        for name, s in extra:
            for name_key, arm, key_count, key_selected in (
                    ("optimistic", "optimistic (a decision)", "answered", "executions"),
                    ("isolated", "isolated map", "measured", "selected_executions")):
                block = s.get(name_key)
                if block:
                    count = block[key_count]
                    if "asked" in block:
                        count = f"answered {count} of {block['asked']}" + "".join(
                            f", {n} `{why}`" for why, n in block["unanswered"].items())
                    lines.append(f"| {name} | {arm} | {count} | "
                                 f"{_share(block[key_selected], block['full_executions'])} | "
                                 f"{block['missed']} of {block['at_risk']} |")
    lines += age_lines(merged["projects"])
    lines += query_lines(merged["projects"])
    lines += cause_lines(merged["projects"])
    if "not_measured" in merged:
        lines += not_measured_lines(merged)
    elif merged["missing"]:
        lines += ["", f"Missing, so not the planned run: {'; '.join(merged['missing'])}."]
    bad = [name for name, p in merged["projects"].items() if not p["sums"]["sums"]]
    if bad:
        lines += ["", f"Counts that do not add up: {', '.join(bad)}."]
    lines += [""] + [f"- {caveat}" for caveat in merged["caveats"]]
    return "\n".join(lines) + "\n"


def age_lines(projects):
    """In a carried walk, per project its measured pairs by the age of the map they selected
    against."""
    aged = [(name, p["sums"]["by_age"]) for name, p in projects.items() if p["sums"].get("by_age")]
    if not aged:
        return []
    lines = ["", "### By map age", "",
             "Commits of the window since the capture of the oldest map a selecting run read.", "",
             "| Project | Map age | Pairs | Test executions selected / full | Skipped "
             "| Missed failures (of at risk) |", "|---|---|---|---|---|---|"]
    for name, buckets in aged:
        for label, b in buckets.items():
            skipped = (f"{1 - b['selected_executions'] / b['full_executions']:.1%}"
                       if b["full_executions"] else "-")
            lines.append(f"| {name} | {label} | {b['measured']} | "
                         f"{_share(b['selected_executions'], b['full_executions'])} | {skipped} | "
                         f"{b['missed']} of {b['at_risk']} |")
    return lines


def _plan_arg(text):
    """The plan, given as its JSON or a file of it."""
    if os.path.isfile(text):
        with open(text, encoding="utf-8") as handle:
            text = handle.read()
    return json.loads(text)


def _write(path, data):
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "w", encoding="utf-8") as handle:
        json.dump(data, handle, indent=1, sort_keys=True)
        handle.write("\n")


def main(argv=None):
    argv = list(sys.argv[1:] if argv is None else argv)
    if argv[:1] == ["plan"]:
        parser = argparse.ArgumentParser(prog="history_replay.py plan")
        parser.add_argument("--window", choices=("full", "latest", "set"), default="full")
        parser.add_argument("--projects", nargs="+", required=True,
                            help="project files' names; with --window set, `all` is every project "
                                 "the set walks")
        parser.add_argument("--isolated", nargs="*", default=[])
        parser.add_argument("--carry-map", action="store_true",
                            help="each window shard carries its map through its commits")
        args = parser.parse_args(argv[1:])
        entries = plan(args.projects, args.window, set(args.isolated), carry=args.carry_map)
        if args.window == "set":
            _, listed = history_set.load(SET_PATH)
            left = sorted({e["project"] for e in history_set.active(listed)} - set(args.projects)
                          if args.projects != ["all"] else ())
            if left:
                print(f"set entries of projects not named, not walked: {', '.join(left)}",
                      file=sys.stderr)
        print(json.dumps(entries))
        return 0
    if argv[:1] == ["merge"]:
        parser = argparse.ArgumentParser(prog="history_replay.py merge")
        parser.add_argument("directory")
        parser.add_argument("--plan", required=True, help="the plan job's JSON, or a file of it")
        parser.add_argument("--out", required=True)
        parser.add_argument("--preflight", help="the preflight job's verdicts, when it ran")
        args = parser.parse_args(argv[1:])
        verdicts = None
        if args.preflight and os.path.isfile(args.preflight):
            with open(args.preflight, encoding="utf-8") as handle:
                verdicts = json.load(handle)
        merged = merge(args.directory, _plan_arg(args.plan), verdicts)
        _write(args.out, merged)
        print(f"{len(merged['projects'])} projects merged; missing: {merged['missing'] or 'none'}; "
              f"not measured: {len(failed(merged['not_measured']))}")
        return 0 if not merged["missing"] and not failed(merged["not_measured"]) \
            and all(p["sums"]["sums"] for p in merged["projects"].values()) else 1
    if argv[:1] == ["preflight"]:
        parser = argparse.ArgumentParser(prog="history_replay.py preflight")
        parser.add_argument("--plan", required=True, help="the plan job's JSON, or a file of it")
        parser.add_argument("--logs", required=True)
        parser.add_argument("--out", required=True, help="the verdicts")
        parser.add_argument("--shards", required=True,
                            help="the plan less declined and refused projects")
        args = parser.parse_args(argv[1:])
        planned = _plan_arg(args.plan)
        import run  # noqa: PLC0415
        verdicts = []
        for entry in planned:
            project = load_project(os.path.join(HERE, "projects", f"{entry['project']}.toml"))
            # A project's first shard of its window, or in a set run its first entry, stands for it.
            first = entry["shard"] == 1 or (entry.get("kind") and entry is next(
                e for e in planned if e["project"] == entry["project"] and e.get("kind")))
            if not first or not maven_build.is_maven(project):
                continue
            logs = os.path.join(os.path.abspath(args.logs), project["name"])
            try:
                checkout = run.checkout_project(project)
                sha = start_of(checkout, entry["args"])
            except (SystemExit, subprocess.CalledProcessError, OSError) as failed_clone:
                verdicts.append({"project": project["name"], "verdict": UNDECIDED, "kind": None,
                                 "detail": f"no checkout: {failed_clone}"[:300]})
                continue
            try:
                verdicts.append(preflight(project, checkout, sha, logs) if sha else
                                {"project": project["name"], "verdict": UNDECIDED, "kind": None,
                                 "detail": "the window holds no commit"})
            except SystemExit as refused:
                # The harness cannot walk it: its shards would die the same way, with no reason
                # on the run page.
                verdicts.append({"project": project["name"], "verdict": REFUSED, "kind": None,
                                 "detail": str(refused)[:300]})
            print(f"{project['name']}: {verdicts[-1]['verdict']} {verdicts[-1].get('kind') or ''}",
                  flush=True)
            # After each project, so a job stopped midway still hands on what it decided.
            _write(args.out, verdicts)
        _write(args.out, verdicts)
        _write(args.shards, without_declined(planned, verdicts))
        return 0
    if argv[:1] == ["page"]:
        parser = argparse.ArgumentParser(prog="history_replay.py page")
        parser.add_argument("history")
        parser.add_argument("--against", metavar="RUN_ID=HISTORY_JSON",
                            help="an earlier set run's merged file, compared over the entries both "
                                 "measured")
        args = parser.parse_args(argv[1:])
        with open(args.history, encoding="utf-8") as handle:
            merged = json.load(handle)
        against = None
        if args.against:
            run_id, path = args.against.split("=", 1)
            with open(path, encoding="utf-8") as handle:
                against = run_id, json.load(handle)
        sys.stdout.write(page(merged, against))
        return 0
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("project", help="the project file")
    parser.add_argument("--checkout", help="the project's clone (default: where run.py puts it)")
    parser.add_argument("--from", dest="start", help="the window starts after this commit")
    parser.add_argument("--to", help="the window's last commit (default: the project's pin)")
    parser.add_argument("--commits", type=int, help="the last N first-parent commits up to --to")
    parser.add_argument("--shard", default="1/1", help="i/n: the i-th of n runs of the window")
    parser.add_argument("--budget-minutes", type=float, default=DEFAULT_BUDGET_MINUTES)
    parser.add_argument("--isolated", action="store_true",
                        help="also walk a map recorded with a fresh test JVM per class")
    parser.add_argument("--carry-map", action="store_true",
                        help="record the map once, at the first parent, and select every commit "
                             "against it as the selecting runs leave it")
    parser.add_argument("--no-explain", action="store_true", help="skip the optimistic ask")
    parser.add_argument("--no-query", action="store_true",
                        help="skip the query ask and its comparison with the selecting run")
    parser.add_argument("--publish", action="store_true",
                        help="publish the plugin under test first")
    parser.add_argument("--logs", help="where the runs' logs go (default: bench/logs/<name>/history)")
    parser.add_argument("--out", required=True)
    args = parser.parse_args(argv)
    if args.carry_map and args.isolated:
        parser.error("--carry-map does not walk an isolated map")
    project = load_project(args.project)
    import run  # noqa: PLC0415
    checkout = os.path.abspath(args.checkout) if args.checkout else run.checkout_project(project)
    index, count = parse_shard(args.shard)
    pairs = shard_of(window(checkout, args.to or project["commit"], args.start, args.commits),
                     index, count)
    if not pairs:
        raise SystemExit(f"{project['name']}: the window holds no commit")
    logs = os.path.abspath(args.logs or os.path.join(HERE, "logs", project["name"], "history",
                                                     f"{index}of{count}"))
    print(f"{project['name']}: shard {index}/{count}, {len(pairs)} commits "
          f"{pairs[0]['sha'][:12]}..{pairs[-1]['sha'][:12]}", flush=True)
    def write(result):
        result["shard"], result["of"] = index, count
        _write(args.out, result)

    result = replay_project(project, checkout, pairs, args.budget_minutes, logs,
                            explain=not args.no_explain, query=not args.no_query,
                            isolated=args.isolated, carry=args.carry_map,
                            publish=args.publish, write=write)
    write(result)
    s = result["sums"]
    print(f"{project['name']}: {s['measured']} of {s['drawn']} measured, selected "
          f"{s['selected_executions']} of {s['full_executions']} executions, missed {s['missed']} "
          f"of {s['at_risk']} at risk; excluded {s['excluded'] or 'none'}")
    return 0 if s["sums"] else 1


if __name__ == "__main__":
    sys.exit(main())
