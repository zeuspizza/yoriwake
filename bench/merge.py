"""Folds a sharded sweep back into one results file per project, or refuses to.

A CI sweep records each project in one job, which captures the map, runs the baseline and fixes the
accepted target list (`run.py --accepted-out`); shards then measure slices of that list
(`run.py --accepted ... --shard K/N`). This takes the header from the recording job and the rows
from the shards, in draw order, and gives the file a single job would have written.

What it refuses, because each would publish a sweep that is not the one planned: a shard that is
missing, doubled or stamped with another selector, grammar or commit; a row count off the accepted
list; a planned project with no output that is not declared missing; a reduced arm missing a member;
and an arm with no row where a miss was possible.

A project whose recording or shard job failed is declared with `--missing NAME=REASON` rather than
holding back every other project's rows: the summary lists it with its reason, so the sweep says
which projects it lacks, and the workflow still fails the run.

A later run that re-measures some of those projects completes the earlier sweep with
`--completes DIR`, the earlier run's unpacked release (its `merged/` and `art/`). The result is one
sweep of both: the earlier run's plan, each project's file from the run that measured it, and a
project still missing with this run's reason if it declared one. A project the earlier run merged
with an isolated or budget arm it did not measure may be re-run, as a whole: every file and entry of
it then comes from this run, so the sweep still holds one draw per project, and if it fails again
the earlier merge stands. It refuses any other project the earlier run merged, one it did not plan,
another arm, and, as any sweep does, files measured under more than one selector or grammar.

The narrowed target stops a single job once enough of its rows narrowed, which a list fixed before
measuring cannot know. So shards measure the whole list, and the merge keeps rows in draw order up
to the one that reaches the target: the sample a single job would have drawn. `pool/v1` stops per
family, so there each family's rows are kept up to the one that reaches that family's target. The
rows past it are counted in `rows_past_target`.

With `--isolated`, the sweep also ran a paired isolated arm: each slice measured its own rows a
second time against a map recorded with a fresh test JVM per class, reusing their ground truth; a
row whose change broke no test was only asked there (`run.asked_only`).
Each project's `isolated-recording.json` and `isolated-shard-<k>-of-<n>.json` become
`<project>.isolated.json`, holding the isolated row of every row the shared file kept, and
`sweep.json` states per project whether that arm ran and both arms' figures over the rows both
measured. An isolated arm that did not finish costs a project that file, never its shared rows.

With `--budget`, the same for a map recorded within an isolated-capture budget over the shared one:
`budget-recording.json` and `budget-shard-<k>-of-<n>.json` become `<project>.budget.json`, and
`sweep.json` holds `budget.<project>` and `budget_arm`.

    python3 bench/merge.py --arm full --planned demo okio --out bench/results DIR
    python3 bench/merge.py --arm full --planned demo okio --missing "okio=its record job failed" ...
    python3 bench/merge.py --arm full --planned okio --completes previous --out bench/results DIR

`DIR/<project>/` holds `recording.json`, `accepted.json` and `shard-<k>-of-<n>.json`, and with a
paired isolated arm `isolated-recording.json` and `isolated-shard-<k>-of-<n>.json`.

With `--ordered`, `sweep.json`'s `ordered` is the figure of the rows' runs in fail-fast order
(`ordered_run.figure`), from fields of their own that no recall figure reads.

`sweep.json`'s `not_measured` names each planned project and arm that measured nothing, with its
cause: what the project's jobs wrote in `DIR/<project>/arms/<arm>[-<k>-of-<n>].json` where they
wrote it, else what the files' absence tells. With `--commit-replay`, the replay arm too, from the
merged real-commit figure. Skips by design are kept there with status `by-design`; the workflow
fails the run on any other entry but `project-broken`, a project whose tests are reached neither
with yoriwake nor without it, which is a finding about the project, and `expected`, on which it only
warns: the budget recording of a project whose file sets `budget_recording_may_lack`, when it ran out
of time. `budget_recorded` names each such project whose recording is there all the same.

`first_builds` holds each merged project's clean first build with yoriwake (`first_build.py`), one
that fails only with yoriwake among them; the workflow fails the run on it. It only warns where nothing but
the test classes the project file lists in `first_build_known_failures` failed.
"""

import argparse
import json
import os
import re
import statistics
import sys
import tomllib

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import corpus_state  # noqa: E402
import family_order  # noqa: E402
import first_build  # noqa: E402
import ordered_run  # noqa: E402
import run  # noqa: E402
from sweep_corpus import BENCH, REDUCED_ARM, project_limit  # noqa: E402

# What every file of one project must agree on, or its rows describe different things.
# `fixture_digest` included: two trees of one fixture are two samples, as two shape sets are.
STAMPS = ("project", "commit", "plugin_commit", "selector_digest", "grammar_digest",
          "fixture_digest")


class Refused(Exception):
    pass


def _key(row):
    if "kind" not in row or "index" not in row:
        raise Refused(f"{row.get('target')}: a row without its kind and index cannot be placed on "
                      f"the accepted list")
    return row["target"], row["kind"], row["index"]


def merge_project(recording, accepted, shards):
    """The results file a single job would have written, from the recording job's header, the
    accepted list and one results file per shard."""
    for name, data in [("the accepted list", accepted)] + [
            (f"shard {s.get('shard')}", s) for s in shards]:
        for stamp in STAMPS:
            if data.get(stamp) != recording.get(stamp):
                raise Refused(f"{recording.get('project')}: {name} has {stamp} "
                              f"{data.get(stamp)!r}, the recording job {recording.get(stamp)!r}")
    # The shape set is a results file's stamp, which the accepted list does not carry.
    for shard in shards:
        if shard.get("target_shapes") != recording.get("target_shapes"):
            raise Refused(f"{recording.get('project')}: shard {shard.get('shard')} has target_shapes "
                          f"{shard.get('target_shapes')!r}, the recording job "
                          f"{recording.get('target_shapes')!r}")
    count = len(accepted["slices"])
    seen = {}
    for shard in shards:
        number, of = shard["shard"]
        if of != count:
            raise Refused(f"{recording['project']}: shard {number} of {of}, but the list was cut "
                          f"into {count}")
        if number in seen:
            raise Refused(f"{recording['project']}: shard {number} of {count} is here twice")
        seen[number] = shard
    missing = [n for n in range(1, count + 1) if n not in seen]
    if missing:
        raise Refused(f"{recording['project']}: no output from "
                      + ", ".join(f"shard {n} of {count}" for n in missing))

    position = {(label, kind, index): at
                for at, (_, kind, index, label) in enumerate(accepted["targets"])}
    rows = {}
    for shard in shards:
        for row in shard.get("mutations") or []:
            key = _key(row)
            if key not in position:
                raise Refused(f"{recording['project']}: {key[0]} is not on the accepted list")
            rows[key] = row
    absent = [label for (label, kind, index) in position if (label, kind, index) not in rows]
    if absent:
        raise Refused(f"{recording['project']}: {len(absent)} accepted target(s) have no row: "
                      + ", ".join(absent[:5]))

    kept = []
    ordered = sorted(rows.values(), key=lambda row: position[_key(row)])
    pool = recording.get("target_shapes") == run.POOL_SHAPES
    if pool:
        # `pool/v1` stops per family: a family's rows after the one that reached its target go,
        # the other families' stay.
        kept, stopped_at = family_order.kept_in_draw_order(
            ordered, accepted.get("family_target"), run.counts_toward_narrowed_target)
    else:
        for row in ordered:
            kept.append(row)
            if run.narrowed_target_reached(kept, accepted.get("narrowed_target")):
                break
    merged = {key: value for key, value in recording.items() if key != "shard"}
    merged.update(mutations=kept, shards=count, rows_past_target=len(ordered) - len(kept))
    # The recording job measured no row, so its per-family counters are empty; a single job's are
    # counted over the rows it kept.
    stops = merged.get("family_order")
    if pool and stops is not None:
        merged["family_order"] = {**stops, "families": family_order.counters(
            kept, stops["cap"], stops["target"], run.counts_toward_narrowed_target)}
    # The compile gate's rejections a single job would have met: those drawn before its last row,
    # or for `pool/v1`, before the row that stopped their family.
    if "rejected" in accepted:
        met = [entry for entry in accepted["rejected"]
               if (entry[3] <= stopped_at.get(entry[1], len(ordered)) if pool
                   else entry[3] < len(kept))]
        merged.update(rejected_targets=[label for label, _, _, _ in met] or None,
                      rejected_mutations=[[label, kind, index] for label, kind, index, _ in met]
                      or None,
                      mutations_rejected=len(met))
    return merged


def merge_directory(path):
    """`merge_project` over a project's directory of downloaded artifacts."""
    def load(name):
        with open(os.path.join(path, name), encoding="utf-8") as handle:
            return json.load(handle)
    shards = [load(name) for name in sorted(os.listdir(path)) if name.startswith("shard-")]
    return merge_project(load("recording.json"), load("accepted.json"), shards)


def short_lists(merged):
    """The projects whose list ended before their own `sweep_limit`, as the last sweeps' stopping points
    said, and that did not reach the narrowed target on it: `{name: [edits, limit]}`. Edits where a
    miss could show may lie past that end; the next sweep gives the project its whole list again."""
    found = {}
    for name, data in sorted(merged.items()):
        rows, target = data.get("mutations") or [], data.get("narrowed_target")
        drawn = max((row.get("sweep_limit") or 0 for row in rows), default=0)
        limit = project_limit(os.path.join(BENCH, "projects", f"{name}.toml"), drawn)
        if target and drawn < limit and not run.narrowed_target_reached(rows, target):
            found[name] = [drawn, limit]
    return found


RAN, DID_NOT_FINISH, NOT_RUN = "ran", "did-not-finish", "not run"


def arm_figures(data, keys, ran=None):
    """One arm's figures over the rows `keys` names: how many, how many narrowed, the median share of
    the suite they selected, the tests and seconds of their selected arms, what recording the arm's
    map took, and the tests missed with their order-dependent part.

    The share is counted from each row's decision (`run.decided_share`), which a row only asked has
    too. The tests and seconds are over `ran`, the rows both arms ran (every row when None)."""
    rows = [row for row in data.get("mutations") or [] if run.row_key(row) in keys]
    runs = [row for row in rows if ran is None or run.row_key(row) in ran]
    seconds = [row.get("selected_seconds") for row in runs]
    shares = [share for share in map(run.decided_share, rows) if share is not None]
    return {"rows": len(rows),
            "narrowed": sum(1 for row in rows if row.get("decision_outcome") == "narrowed"),
            "share_median": round(statistics.median(shares), 4) if shares else None,
            "tests_run": sum(row.get("selected_distinct") or 0 for row in runs),
            # None when a row has no time: a sum over the others would read as the arm's.
            "selected_seconds": (round(sum(seconds), 1)
                                 if all(isinstance(s, (int, float)) for s in seconds) else None),
            "recording_seconds": data.get("capture_seconds"),
            "missed": sum(len(row.get("missed") or []) for row in rows),
            "not_reached": not_reached(rows),
            "order_dependent": sum(len(order_dependent_misses(row)) for row in rows)}


def not_reached(rows):
    """The failures whose test was selected by a build that ended at the project's own time limit
    before it ran: neither caught nor missed."""
    return sum(len(row.get("not_reached") or []) for row in rows)


def order_dependent_misses(row):
    """The row's missed tests that passed alone against the same mutated tree: a name in
    `order_dependent` that is not missed counts for nothing, so the other misses stay whole."""
    alone = set(row.get("order_dependent") or [])
    return [test for test in row.get("missed") or [] if test in alone]


def recall(rows):
    """The recall figures over `rows`: the changes where a miss was possible and the failures
    induced on them, the tests missed (over every row; a forced one has none), of which
    order-dependent and other, the undetermined and the not reached. Order-dependent misses stay among
    the missed: the split names them, it never takes them out. A failure not reached is not among the
    induced: no selection was asked about it to the end."""
    possible = [row for row in rows if corpus_state.miss_was_possible(row)]
    missed = sum(len(row.get("missed") or []) for row in rows)
    order_dependent = sum(len(order_dependent_misses(row)) for row in rows)
    return {"changes": len(possible),
            "induced": sum(row.get("full_failures") or 0 for row in possible) - not_reached(possible),
            "missed": missed, "order_dependent": order_dependent,
            "other": missed - order_dependent, "not_reached": not_reached(rows),
            "undetermined": sum(len(row.get("undetermined") or [])
                                + len(row.get("shared_key") or []) for row in rows)}


# A test induced on changes to this many distinct files of one project, and seen passing in the
# selected arm on one of them, fails on more than the change: flagged, never subtracted.
UNSTABLE_FILES = 3
# Targets that name a whole commit rather than a file, each `<kind>::<sha>`.
WHOLE_COMMIT_TARGETS = ("revert::", "commit::")


def unstable(rows):
    """The tests of one project's rows that fail on changes unrelated to each other: induced on
    changes to `UNSTABLE_FILES` or more distinct files, and run and passed by the selected arm on
    at least one of those rows. Every row counts, forced ones included; a row that did not measure
    `ran_but_passed` adds no pass. A report only: no figure leaves such a test out. A revert or
    commit replay (`revert::<sha>`, `commit::<sha>`) is a change of its own, keyed by its whole
    target."""
    files, passed = {}, set()
    for row in rows:
        target = str(row.get("target") or "")
        path = target if target.startswith(WHOLE_COMMIT_TARGETS) else target.split("::")[0]
        ran = set(row.get("ran_but_passed") or [])
        for test in row.get("induced") or []:
            files.setdefault(test, set()).add(path)
            if test in ran:
                passed.add(test)
    return sorted(test for test, paths in files.items()
                  if len(paths) >= UNSTABLE_FILES and test in passed)


def merge_isolated(merged, recording, shards, arm="isolated"):
    """`(file, state)` of one project's paired isolated arm: `<project>.isolated.json`, or None
    where the arm did not finish, and the project's entry of `sweep.json`.

    The file holds the isolated row of each row the merged shared file kept, in that order: the
    rows past the narrowed target go with their shared rows. A slice whose isolated arm left no
    file takes its rows out of the comparison and nothing else: the state says how many slices
    measured it, and both arms' figures are over the rows both have. A recording that did not
    finish, no slice at all and a file under other stamps than the shared arm's are each
    `did-not-finish` with the reason, and the shared file is what it was. `arm` is `isolated` or
    `budget`, the budget arm's file paired the same way.
    """
    if merged.get("build_tool") == run.maven_build.MAVEN:
        return None, {"status": NOT_RUN,
                      "reason": "a Maven project, which has no isolated capture"
                                + ("" if arm == "isolated" else " budget")}
    if recording is None:
        return None, {"status": DID_NOT_FINISH, "reason": f"the {arm} recording left no map"}
    count = merged.get("shards")
    for name, data in [(f"the {arm} recording", recording)] + [
            (f"{arm} shard {s.get('shard')}", s) for s in shards]:
        for stamp in STAMPS + ("target_shapes",):
            if data.get(stamp) != merged.get(stamp):
                return None, {"status": DID_NOT_FINISH,
                              "reason": f"{name} has {stamp} {data.get(stamp)!r}, the shared arm "
                                        f"{merged.get(stamp)!r}"}
    have = {(s.get("shard") or [None])[0] for s in shards} & set(range(1, (count or 0) + 1))
    if not have:
        return None, {"status": DID_NOT_FINISH,
                      "reason": f"0 of {count} slices measured their {arm} arm"}
    rows = {}
    for shard in shards:
        for row in shard.get("mutations") or []:
            if "kind" in row and "index" in row:
                rows[run.row_key(row)] = row
    shared_keys = [run.row_key(row) for row in merged.get("mutations") or []]
    kept = [rows[key] for key in shared_keys if key in rows]
    data = {**{key: value for key, value in recording.items() if key != "shard"},
            "baseline_seconds": merged.get("baseline_seconds"),
            "paired_with": f"{merged.get('project')}.json",
            "mutations": kept, "shards": count}
    paired = {run.row_key(row) for row in kept
              if row.get("status") in ("checked", "no-effect")}
    ran = paired - {run.row_key(row) for row in kept if row.get("selected_arm_from") == "asked"}
    return data, {"status": RAN, "slices_measured": len(have), "slices": count,
                  "paired_rows": len(paired), "asked_rows": len(paired) - len(ran),
                  "shared_rows": len(shared_keys),
                  "shared": arm_figures(merged, paired, ran), arm: arm_figures(data, paired, ran)}


def isolated_directory(path, merged, arm="isolated"):
    """`merge_isolated` over a project's directory of downloaded artifacts."""
    def load(name):
        with open(os.path.join(path, name), encoding="utf-8") as handle:
            return json.load(handle)
    names = sorted(os.listdir(path)) if os.path.isdir(path) else []
    # Whatever is wrong with these files, the shared files beside them are still written.
    try:
        recording = (load(f"{arm}-recording.json") if f"{arm}-recording.json" in names
                     else None)
        shards = [load(name) for name in names if name.startswith(f"{arm}-shard-")]
        return merge_isolated(merged, recording, shards, arm)
    except Exception as error:
        return None, {"status": DID_NOT_FINISH,
                      "reason": f"an {arm} file could not be read ({type(error).__name__})"}


# The status of a `not_measured` entry: a failure, or a skip by design that never turns a run red.
NOT_MEASURED, BY_DESIGN = "not-measured", "by-design"
# And one that is no failure of the sweep's: the project builds neither with yoriwake nor without.
PROJECT_BROKEN = "project-broken"
# And one the project's file says to expect: the workflow warns and stays green.
EXPECTED = "expected"
# The causes it may have: the recording never ran, or not to its end.
OUT_OF_TIME = ("too-few-minutes", "out-of-time")
ARM_ORDER = ("shared", "isolated", "budget", "replay")
# What `commit_replay.py` says of a project it never replays, whatever the run: no failure.
REPLAY_BY_DESIGN = ("no upstream history", "a fixture", "a Maven project")


def _entry(project, arm, slice_, status, cause, detail):
    return {"project": project, "arm": arm, "slice": slice_, "status": status, "cause": cause,
            "cause_detail": (detail or "")[:300] or None}


def read_outcomes(path):
    """What a project's jobs wrote of each arm they ran (`arms/<arm>[-<k>].json`), by file stem."""
    folder = os.path.join(path, "arms")
    outcomes = {}
    for name in sorted(os.listdir(folder)) if os.path.isdir(folder) else []:
        if not name.endswith(".json"):
            continue
        try:
            with open(os.path.join(folder, name), encoding="utf-8") as handle:
                outcome = json.load(handle)
            if not isinstance(outcome, dict):
                raise ValueError("not an object")
        except (OSError, ValueError) as error:
            outcome = {"status": NOT_MEASURED, "cause": "no-outcome",
                       "cause_detail": f"{name} could not be read ({type(error).__name__})"}
        outcomes[name[:-len(".json")]] = outcome
    return outcomes


def _written(project, arm, slice_, outcome):
    """The entry an outcome file states, or None for an arm that ran."""
    if outcome is None or outcome.get("status") == RAN:
        return None
    status = outcome.get("status")
    status = status if status in (BY_DESIGN, PROJECT_BROKEN) else NOT_MEASURED
    return _entry(project, arm, slice_, status, outcome.get("cause") or "no-outcome",
                  outcome.get("cause_detail"))


def merged_arm_entries(path, name, arm, merged, state, outcomes):
    """A merged project's isolated or budget arm where it measured nothing: the whole arm when its
    recording did not reach the slices, else each slice without its rows. A cause its jobs wrote
    goes before one read from the files' absence."""
    recorded = outcomes.get(arm)
    written = _written(name, arm, None, recorded)
    if written:
        return [written]
    if state.get("status") == NOT_RUN:
        return [_entry(name, arm, None, BY_DESIGN, "maven", state.get("reason"))]
    if not os.path.isfile(os.path.join(path, f"{arm}-recording.json")):
        return [_entry(name, arm, None, NOT_MEASURED,
                       "upload-failed" if recorded else "no-outcome", state.get("reason"))]
    count = merged.get("shards") or 0
    entries = []
    for k in range(1, count + 1):
        if os.path.isfile(os.path.join(path, f"{arm}-shard-{k}-of-{count}.json")):
            continue
        outcome = outcomes.get(f"{arm}-{k}-of-{count}")
        entries.append(_written(name, arm, f"{k}/{count}", outcome) or _entry(
            name, arm, f"{k}/{count}", NOT_MEASURED, "upload-failed" if outcome else "no-outcome",
            f"slice {k} of {count} left no {arm} rows"))
    if not entries and state.get("status") != RAN:
        # Every file is there and the merge still could not pair them: another stamp, a bad file.
        entries.append(_entry(name, arm, None, NOT_MEASURED, "not-merged", state.get("reason")))
    return entries


SLICE_STEM = re.compile(r"(\w+)-(\d+)-of-(\d+)")


def declared_entries(name, reason, arms, outcomes):
    """One entry per planned arm of a project declared missing: the first cause its jobs wrote
    for that arm, the record job's before a slice's, else the reason it was declared."""
    entries = []
    for arm in arms:
        found = [(None, outcomes.get(arm))]
        for stem, outcome in outcomes.items():
            sliced = SLICE_STEM.fullmatch(stem)
            if sliced and sliced.group(1) == arm:
                found.append((f"{sliced.group(2)}/{sliced.group(3)}", outcome))
        found[1:] = sorted(found[1:], key=lambda e: int(e[0].split("/")[0]))
        written = [_written(name, arm, slice_, outcome) for slice_, outcome in found]
        entries.append(next((e for e in written if e), None)
                       or _entry(name, arm, None, NOT_MEASURED, "no-outcome", reason))
    return entries


def replay_entries(planned, replay, outcomes):
    """The planned projects the real-commit figure lacks: each with no replay file, with what its
    replay job wrote, and each not replayed, by design or not by `commit_replay.py`'s reason.
    `replay` is the merged figure, None where it was not written."""
    entries = []
    if replay is None:
        return [_written(name, "replay", None, outcomes[name].get("replay"))
                or _entry(name, "replay", None, NOT_MEASURED, "replay-failed",
                          "the real-commit figure was not merged")
                for name in planned]
    for name in replay.get("missing") or []:
        if name in planned:
            outcome = outcomes[name].get("replay")
            entries.append(_written(name, "replay", None, outcome) or _entry(
                name, "replay", None, NOT_MEASURED, "upload-failed" if outcome else "no-outcome",
                "no replay file"))
    for name, reason in (replay.get("not_replayed") or {}).items():
        if name in planned:
            status = BY_DESIGN if str(reason).startswith(REPLAY_BY_DESIGN) else NOT_MEASURED
            entries.append(_entry(name, "replay", None, status, "not-replayed", reason))
    return entries


def not_measured(artifacts, planned, merged, missing, summary, arms, replay=False):
    """`sweep.json`'s `not_measured`: each planned project and arm of this run that measured
    nothing, with its cause. `arms` are the planned arms besides replay; `replay` is the merged
    real-commit figure, None where it was not written, or False where no commit was replayed."""
    outcomes = {name: read_outcomes(os.path.join(artifacts, name)) for name in planned}
    entries = []
    for name in planned:
        if name in missing:
            entries += declared_entries(name, missing[name], arms, outcomes[name])
            continue
        for arm in arms:
            if arm != "shared" and name in merged:
                entries += merged_arm_entries(os.path.join(artifacts, name), name, arm,
                                              merged[name], summary[arm][name], outcomes[name])
    if replay is not False:
        entries += replay_entries(planned, replay, outcomes)
    return entries


# The project file's keys: why its budget recording may be lacking, and the test classes that fail in
# its clean first build with yoriwake, each with the reason.
MAY_LACK, KNOWN_FAILURES = "budget_recording_may_lack", "first_build_known_failures"


def project_key(name, key):
    """What the project's file sets for `key`; None without the file or the key."""
    try:
        with open(os.path.join(BENCH, "projects", f"{name}.toml"), "rb") as handle:
            return tomllib.load(handle).get(key)
    except (OSError, tomllib.TOMLDecodeError):
        return None


def expected(entries):
    """The entries, each budget recording that ran out of time marked `expected` where the project's
    file says it may. No other arm, cause or slice: a slice's map was recorded."""
    marked = []
    for entry in entries:
        reason = (project_key(entry.get("project"), MAY_LACK)
                  if entry.get("arm") == "budget" and entry.get("slice") is None
                  and entry.get("status") == NOT_MEASURED and entry.get("cause") in OUT_OF_TIME else None)
        marked.append({**entry, "status": EXPECTED, "expected_because": str(reason)} if reason else entry)
    return marked


def judged_first_build(name, record):
    """The project's first build, its status `first_build.KNOWN` where it failed only with yoriwake and
    in nothing but test classes its file lists."""
    known = project_key(name, KNOWN_FAILURES)
    if not isinstance(known, dict) or not first_build.only_known_failures(record, known):
        return record
    return {**record, "status": first_build.KNOWN, "known_because": first_build.reasons(record, known)}


def _in_order(entries):
    return sorted(entries, key=lambda e: (str(e.get("project")), ARM_ORDER.index(e["arm"])
                                          if e.get("arm") in ARM_ORDER else len(ARM_ORDER),
                                          int(str(e.get("slice") or 0).split("/")[0])))


def check_sweep(planned, merged, arm, isolated, missing=None):
    """The sweep-level refusals over the merged files, and the summary that states what ran.

    `missing` maps each project declared missing to why; one also merged is a contradiction.
    """
    missing = missing or {}
    # Two selectors' rows in one recall figure describe neither; commits that share one may differ.
    # `maven_digest` is on Maven files only, so a sweep of both build tools agrees on the others.
    for stamp in ("selector_digest", "grammar_digest", "maven_digest"):
        by_value = {}
        for name, data in sorted(merged.items()):
            if data.get(stamp) is not None:
                by_value.setdefault(data[stamp], []).append(name)
        if len(by_value) > 1:
            raise Refused(f"the merged files were measured under {len(by_value)} {stamp}s: "
                          + "; ".join(f"{value} ({', '.join(names)})"
                                      for value, names in sorted(by_value.items())))
    unplanned = sorted(name for name in missing if name not in planned)
    if unplanned:
        raise Refused(f"declared missing but not planned: {', '.join(unplanned)}")
    both = sorted(name for name in missing if name in merged)
    if both:
        raise Refused(f"declared missing but merged: {', '.join(both)}")
    absent = [name for name in planned if name not in merged and name not in missing]
    if absent:
        raise Refused(f"no output for planned project(s): {', '.join(absent)}")
    if arm == "reduced":
        short = [name for name in REDUCED_ARM if name not in merged]
        if short:
            raise Refused(f"the reduced arm needs {', '.join(REDUCED_ARM)}; {', '.join(short)} "
                          f"is missing, and a partial arm is not the arm")
    possible = sum(1 for data in merged.values() for row in data.get("mutations") or []
                   if corpus_state.miss_was_possible(row))
    if not possible:
        raise Refused(f"the {arm} arm has no row that could have missed a failure, so its recall "
                      f"figure would be a statement about nothing")
    commits = sorted({data.get("plugin_commit") for data in merged.values()} - {None})
    flagged = {name: unstable(data.get("mutations") or []) for name, data in sorted(merged.items())}
    return {"arm": arm, "projects": sorted(merged), "missing": dict(sorted(missing.items())),
            "miss_possible_rows": possible, "isolated_arm": RAN if isolated else NOT_RUN,
            "plugin_commits": commits,
            "first_builds": {name: judged_first_build(name, data["first_build"]) for name, data in sorted(merged.items())
                             if data.get("first_build")},
            "recall": recall([row for data in merged.values()
                              for row in data.get("mutations") or []]),
            "unstable": {name: tests for name, tests in flagged.items() if tests},
            "short_lists": short_lists(merged)}


def complete(directory, arm, planned, merged, missing, arms=()):
    """This run's projects folded into the earlier sweep unpacked at `directory`: the plan, the
    merged files and the missing projects of both, for `check_sweep` to judge as one sweep. `arms`
    are the paired arms this run measures, which a redone project needs as the earlier run did."""
    found = [os.path.join(root, "sweep.json") for root, _, names
             in os.walk(os.path.join(directory, "merged")) if "sweep.json" in names]
    if len(found) != 1:
        raise Refused(f"{directory}/merged holds {len(found)} sweep.json files, not one")
    with open(found[0], encoding="utf-8") as handle:
        earlier = json.load(handle)
    if earlier.get("arm") != arm:
        raise Refused(f"the earlier sweep is the {earlier.get('arm')} arm, this one the {arm} arm")
    # Only what the earlier sweep lacks. A merged project whose isolated or budget arm measured
    # nothing is redone whole, its arms on one runner as ever; one fully measured would be a second
    # draw to choose from.
    lacking = {entry.get("project") for entry in earlier.get("not_measured") or []
               if entry.get("status") in (NOT_MEASURED, EXPECTED)
               and entry.get("arm") in ("isolated", "budget")}
    redone = sorted(name for name in planned if name in earlier["projects"])
    whole = [name for name in redone if name not in lacking]
    if whole:
        raise Refused(f"the earlier sweep already merged {', '.join(whole)}; only a project whose "
                      f"isolated or budget arm it did not measure is re-run")
    # Its files replace the earlier ones whole: an arm the earlier run measured and this one does
    # not would be lost, one it lacked and this one does not run would read as measured.
    dropped = sorted(a for a in ("isolated", "budget", "ordered") if a in earlier and a not in arms)
    if redone and dropped:
        raise Refused(f"re-running {', '.join(redone)} without the {' and '.join(dropped)} arm the "
                      f"earlier sweep measured")
    unplanned = sorted(name for name in planned
                       if name not in earlier["missing"] and name not in redone)
    if unplanned:
        raise Refused(f"the earlier sweep did not plan {', '.join(unplanned)}")
    unplanned = sorted(name for name in missing if name not in planned)
    if unplanned:
        raise Refused(f"declared missing but not planned: {', '.join(unplanned)}")
    union = {name: merge_directory(os.path.join(directory, "art", name))
             for name in earlier["projects"]}
    union.update(merged)
    # A redone project that failed again keeps the earlier merge and what it did not measure.
    stands = {name for name in redone if name not in merged}
    missing = {name: reason for name, reason in missing.items() if name not in stands}
    # A project this run planned is missing only if this run says so; the earlier reason would hide
    # one that left no output.
    still = {name: reason for name, reason in earlier["missing"].items() if name not in planned}
    # What the earlier sweep did not measure stays so for the projects this run did not re-run; a
    # sweep written before the list has its missing projects to go on.
    if "not_measured" in earlier:
        kept = [e for e in earlier["not_measured"]
                if e.get("project") not in planned or e.get("project") in stands]
    else:
        kept = [_entry(name, "shared", None, NOT_MEASURED, "no-outcome", reason)
                for name, reason in sorted(still.items())]
    return earlier["projects"] + sorted(earlier["missing"]), union, {**still, **missing}, kept, stands


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("artifacts", help="a directory holding one directory per project")
    parser.add_argument("--planned", nargs="+", required=True)
    parser.add_argument("--missing", action="append", default=[], metavar="NAME=REASON",
                        help="a planned project whose recording or shard job failed, and why")
    parser.add_argument("--arm", choices=("full", "reduced"), required=True)
    parser.add_argument("--isolated", action="store_true", help="the isolated arm ran")
    parser.add_argument("--budget", action="store_true", help="the budget arm ran")
    parser.add_argument("--ordered", action="store_true",
                        help="the slices ran their narrowed edits that broke a test in fail-fast order too")
    parser.add_argument("--out", required=True)
    parser.add_argument("--completes", metavar="DIR",
                        help="the earlier sweep's unpacked release, which this run completes")
    parser.add_argument("--commit-replay", metavar="FILE",
                        help="the merged real-commit figure, of a run that replayed commits")
    args = parser.parse_args(argv)
    try:
        missing = {}
        for entry in args.missing:
            name, _, reason = entry.partition("=")
            if not name or not reason:
                raise Refused(f"--missing takes NAME=REASON, not {entry!r}")
            missing[name] = reason
        merged = {name: merge_directory(os.path.join(args.artifacts, name))
                  for name in args.planned
                  if name not in missing and os.path.isdir(os.path.join(args.artifacts, name))}
        planned, own, declared, earlier = args.planned, sorted(merged), dict(missing), []
        if args.completes:
            paired = [arm for arm in ("isolated", "budget", "ordered") if getattr(args, arm)]
            planned, merged, missing, earlier, stands = complete(args.completes, args.arm, planned,
                                                                 merged, missing, paired)
            # This run's failure of a project whose earlier merge stands is not that project's word.
            declared = {name: reason for name, reason in declared.items() if name not in stands}
        summary = check_sweep(planned, merged, args.arm, args.isolated, missing)
        arm_files = {"isolated": {}, "budget": {}}
        for arm, ran in (("isolated", args.isolated), ("budget", args.budget)):
            if not ran:
                continue
            # Of this run's projects: an earlier run's isolated files are not carried over.
            summary[arm] = {}
            for name in own:
                arm_files[arm][name], summary[arm][name] = isolated_directory(
                    os.path.join(args.artifacts, name), merged[name], arm)
            # The sweep's own word for the arm is its best project's: ran with one file written.
            states = {state["status"] for state in summary[arm].values()}
            summary[f"{arm}_arm"] = next((s for s in (RAN, DID_NOT_FINISH) if s in states),
                                         NOT_RUN)
        # Also of a completion without them, whose earlier rows hold theirs.
        if args.ordered or any(row.get("ordered") for data in merged.values() for row in data.get("mutations") or []):
            summary["ordered"] = ordered_run.figure(merged)
        replay = False
        if args.commit_replay:
            try:
                with open(args.commit_replay, encoding="utf-8") as handle:
                    replay = json.load(handle)
            except (OSError, ValueError):
                replay = None
        arms = ["shared"] + [arm for arm in ("isolated", "budget") if getattr(args, arm)]
        summary["not_measured"] = _in_order(expected(earlier + not_measured(
            args.artifacts, args.planned, {name: merged[name] for name in own}, declared, summary,
            arms, replay)))
        if args.budget:
            summary["budget_recorded"] = [
                name for name in own if project_key(name, MAY_LACK)
                and os.path.isfile(os.path.join(args.artifacts, name, "budget-recording.json"))]
    except Refused as refused:
        print(f"REFUSED: {refused}", file=sys.stderr)
        return 1
    os.makedirs(args.out, exist_ok=True)
    for name, data in merged.items():
        # A named shape set lands in its own directory, as `run.py` writes it.
        shapes = data.get("target_shapes") or run.DEFAULT_SHAPES
        out_path, _ = run.results_location(args.out, "", name, shapes)
        os.makedirs(os.path.dirname(out_path), exist_ok=True)
        with open(out_path, "w", encoding="utf-8") as handle:
            json.dump(data, handle, indent=1)
        for arm, files in arm_files.items():
            if files.get(name) is not None:
                with open(run.results_location(args.out, "", name, shapes,
                                               isolated=arm == "isolated",
                                               budget=arm == "budget")[0], "w",
                          encoding="utf-8") as handle:
                    json.dump(files[name], handle, indent=1)
    # Beside the files it summarises: a named set's sweep never replaces the default set's.
    shapes = {data.get("target_shapes") or run.DEFAULT_SHAPES for data in merged.values()}
    if len(shapes) > 1:
        print(f"REFUSED: one sweep holds projects of the {sorted(shapes)} shape sets", file=sys.stderr)
        return 1
    sweep_dir = args.out if shapes <= {run.DEFAULT_SHAPES} else os.path.join(
        args.out, run.shape_folder(sorted(shapes - {run.DEFAULT_SHAPES})[0]))
    os.makedirs(sweep_dir, exist_ok=True)
    with open(os.path.join(sweep_dir, "sweep.json"), "w", encoding="utf-8") as handle:
        json.dump(summary, handle, indent=1)
    print(json.dumps(summary))
    return 0


if __name__ == "__main__":
    sys.exit(main())
