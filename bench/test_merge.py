"""Tests for `merge.py`: shards of one project fold into the file a single job would have written,
and a sweep that lost a project, a shard or its evidence is refused rather than published.

Cases return a count of failed checks; one `test_*` entry point asserts.

    python3 bench/test_merge.py
"""

import contextlib
import io
import json
import os
import shutil
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import merge  # noqa: E402
import run  # noqa: E402
import sweep_page  # noqa: E402

STAMPS = {"project": "demo", "commit": "c0ffee", "plugin_commit": "p1", "selector_digest": "s1",
          "grammar_digest": "g1"}


def fail(message):
    print(f"  FAIL: {message}")
    return 1


def _row(position, narrowed=False, broke=False):
    return {"target": f"src/A{position}.java::body::{position}", "kind": "body", "index": position,
            "status": "checked", "selected_distinct": 1 if narrowed else 5, "full_distinct": 5,
            "full_failures": 1 if broke else 0}


def _accepted(count, slices, narrowed_target=None):
    return {**STAMPS, "narrowed_target": narrowed_target, "slices": slices,
            "targets": [[f"src/A{i}.java", "body", i, f"src/A{i}.java::body::{i}"]
                        for i in range(count)]}


def _shard(rows, number, of):
    return {**STAMPS, "shard": [number, of], "mutations": rows}


def _recording():
    return {**STAMPS, "capture_seconds": 10.0, "baseline_seconds": 4.0, "mutations": []}


def _refused(call):
    try:
        call()
    except merge.Refused as refused:
        return str(refused)
    return None


def case_shards_fold_into_the_single_job_file_in_draw_order():
    rows = [_row(i) for i in range(5)]
    merged = merge.merge_project(_recording(), _accepted(5, [[0, 2], [2, 5]]),
                                 [_shard(rows[2:], 2, 2), _shard(rows[:2], 1, 2)])
    failures = 0
    if [r["index"] for r in merged["mutations"]] != [0, 1, 2, 3, 4]:
        failures += fail(f"rows out of draw order: {[r['index'] for r in merged['mutations']]}")
    if merged["capture_seconds"] != 10.0 or merged["baseline_seconds"] != 4.0:
        failures += fail("the header is not the recording job's")
    if "shard" in merged or merged.get("shards") != 2:
        failures += fail(f"the merged file does not say it came from 2 shards: {merged.get('shards')}")
    return failures


def case_a_missing_or_doubled_shard_is_refused():
    rows = [_row(i) for i in range(4)]
    accepted = _accepted(4, [[0, 2], [2, 4]])
    failures = 0
    why = _refused(lambda: merge.merge_project(_recording(), accepted, [_shard(rows[:2], 1, 2)]))
    if not why or "shard 2 of 2" not in why:
        failures += fail(f"a missing shard: {why}")
    why = _refused(lambda: merge.merge_project(_recording(), accepted,
                                               [_shard(rows[:2], 1, 2), _shard(rows[:2], 1, 2),
                                                _shard(rows[2:], 2, 2)]))
    if not why or "twice" not in why:
        failures += fail(f"a doubled shard: {why}")
    return failures


def case_a_row_count_off_the_list_is_refused():
    rows = [_row(i) for i in range(4)]
    accepted = _accepted(4, [[0, 2], [2, 4]])
    failures = 0
    why = _refused(lambda: merge.merge_project(_recording(), accepted,
                                               [_shard(rows[:2], 1, 2), _shard(rows[2:3], 2, 2)]))
    if not why or "src/A3.java::body::3" not in why:
        failures += fail(f"a target with no row: {why}")
    stray = dict(_row(9))
    why = _refused(lambda: merge.merge_project(_recording(), accepted,
                                               [_shard(rows[:2], 1, 2),
                                                _shard(rows[2:] + [stray], 2, 2)]))
    if not why or "not on the accepted list" not in why:
        failures += fail(f"a row off the list: {why}")
    return failures


def case_a_shard_measured_under_another_stamp_is_refused():
    rows = [_row(i) for i in range(2)]
    other = {**_shard(rows[1:], 2, 2), "selector_digest": "s2"}
    why = _refused(lambda: merge.merge_project(_recording(), _accepted(2, [[0, 1], [1, 2]]),
                                               [_shard(rows[:1], 1, 2), other]))
    return 0 if why and "selector_digest" in why else fail(f"a mixed selector: {why}")


def case_a_shard_measured_on_another_fixture_tree_is_refused():
    rows = [_row(i) for i in range(2)]
    other = {**_shard(rows[1:], 2, 2), "fixture_digest": "f2"}
    why = _refused(lambda: merge.merge_project(_recording(), _accepted(2, [[0, 1], [1, 2]]),
                                               [_shard(rows[:1], 1, 2), other]))
    return 0 if why and "fixture_digest" in why else fail(f"a mixed fixture tree: {why}")


def case_a_row_with_no_kind_or_index_is_refused_by_name_not_crashed_on():
    rows = [_row(0), {"target": "src/A1.java::body::1", "status": "stalled"}]
    why = _refused(lambda: merge.merge_project(_recording(), _accepted(2, [[0, 2]]),
                                               [_shard(rows, 1, 1)]))
    return 0 if why and "src/A1.java::body::1" in why else fail(f"a label-only row: {why}")


def case_rows_past_the_narrowed_target_are_dropped_and_counted():
    rows = [_row(0, narrowed=True), _row(1), _row(2, narrowed=True), _row(3, narrowed=True)]
    merged = merge.merge_project(_recording(), _accepted(4, [[0, 2], [2, 4]], narrowed_target=2),
                                 [_shard(rows[:2], 1, 2), _shard(rows[2:], 2, 2)])
    failures = 0
    if [r["index"] for r in merged["mutations"]] != [0, 1, 2]:
        failures += fail(f"kept {[r['index'] for r in merged['mutations']]}, not the prefix "
                         f"ending at the row that reached the target")
    if merged.get("rows_past_target") != 1:
        failures += fail(f"dropped rows not counted: {merged.get('rows_past_target')}")
    return failures


def case_rejections_drawn_past_the_narrowed_target_are_dropped_with_the_rows():
    rows = [_row(0, narrowed=True), _row(1, narrowed=True), _row(2), _row(3)]
    accepted = _accepted(4, [[0, 4]], narrowed_target=2)
    accepted["rejected"] = [["src/X.java::body::0", "body", 0, 1],
                            ["src/Y.java::body::1", "body", 1, 3]]
    merged = merge.merge_project(_recording(), accepted, [_shard(rows, 1, 1)])
    failures = 0
    if merged.get("rejected_targets") != ["src/X.java::body::0"] or merged.get("mutations_rejected") != 1:
        failures += fail(f"rejections after truncation: {merged.get('rejected_targets')} "
                         f"{merged.get('mutations_rejected')}")
    if merged.get("rejected_mutations") != [["src/X.java::body::0", "body", 0]]:
        failures += fail(f"rejected mutations after truncation: {merged.get('rejected_mutations')}")
    return failures


def case_the_list_run_writes_is_the_list_shard_and_merge_read():
    import argparse  # noqa: PLC0415
    import run  # noqa: PLC0415
    args = argparse.Namespace(limit=4, narrowed_target=1, timing_cap=None, recall_only=True,
                              ground_truth="full")
    targets = [[f"src/A{i}.java", "body", i, f"src/A{i}.java::body::{i}"] for i in range(2)]
    with tempfile.TemporaryDirectory() as root:
        path = os.path.join(root, "accepted.json")
        run.write_accepted(path, {"name": "demo", "commit": "c0ffee"}, "g1", targets,
                           [["src/R.java::body::0", "body", 0, 1]], args)
        with open(path, encoding="utf-8") as handle:
            accepted = json.load(handle)
    failures = 0
    for key in ("timing_cap", "recall_only", "ground_truth", "narrowed_target", "targets",
                "rejected") + merge.STAMPS:
        if key not in accepted:
            failures += fail(f"the accepted list lacks {key}, which shard.py or merge.py reads")
    accepted["slices"] = [[0, 2]]
    recording = {**{key: accepted[key] for key in merge.STAMPS}, "mutations": []}
    shard = {**recording, "shard": [1, 1],
             "mutations": [dict(_row(0, narrowed=True), target=targets[0][3]),
                           dict(_row(1), target=targets[1][3])]}
    merged = merge.merge_project(recording, accepted, [shard])
    if len(merged["mutations"]) != 1 or merged.get("mutations_rejected") != 0:
        failures += fail(f"a list run wrote did not merge as written: {merged['mutations']} "
                         f"{merged.get('mutations_rejected')}")
    return failures


def case_a_rerun_shard_replaces_only_its_rows():
    with tempfile.TemporaryDirectory() as root:
        project = os.path.join(root, "demo")
        os.makedirs(project)
        rows = [_row(i) for i in range(4)]
        for name, data in (("recording.json", _recording()),
                           ("accepted.json", _accepted(4, [[0, 2], [2, 4]])),
                           ("shard-1-of-2.json", _shard(rows[:2], 1, 2)),
                           ("shard-2-of-2.json", _shard(rows[2:], 2, 2))):
            with open(os.path.join(project, name), "w", encoding="utf-8") as handle:
                json.dump(data, handle)
        rerun = [dict(r, selected_distinct=2) for r in rows[2:]]
        with open(os.path.join(project, "shard-2-of-2.json"), "w", encoding="utf-8") as handle:
            json.dump(_shard(rerun, 2, 2), handle)
        merged = merge.merge_directory(project)
    picked = [r["selected_distinct"] for r in merged["mutations"]]
    return 0 if picked == [5, 5, 2, 2] else fail(f"after a rerun of shard 2: {picked}")


def case_a_sweep_missing_a_project_or_a_reduced_member_is_refused():
    miss = _row(0, narrowed=True, broke=True)
    demo = {**_recording(), "mutations": [miss]}
    failures = 0
    why = _refused(lambda: merge.check_sweep(["demo", "okio"], {"demo": demo}, arm="full",
                                             isolated=False))
    if not why or "okio" not in why:
        failures += fail(f"a missing project: {why}")
    reduced = {name: {**demo, "project": name} for name in merge.REDUCED_ARM[:-1]}
    why = _refused(lambda: merge.check_sweep(list(reduced), reduced, arm="reduced",
                                             isolated=False))
    if not why or merge.REDUCED_ARM[-1] not in why:
        failures += fail(f"a reduced arm without {merge.REDUCED_ARM[-1]}: {why}")
    return failures


def case_a_project_declared_missing_is_listed_with_why_not_refused():
    demo = {**_recording(), "mutations": [_row(0, narrowed=True, broke=True)]}
    failures = 0
    summary = merge.check_sweep(["demo", "okio"], {"demo": demo}, arm="full", isolated=False,
                                missing={"okio": "its record job failed"})
    if summary.get("missing") != {"okio": "its record job failed"} or summary["projects"] != ["demo"]:
        failures += fail(f"a declared missing project: {summary}")
    why = _refused(lambda: merge.check_sweep(["demo"], {"demo": demo}, arm="full", isolated=False,
                                             missing={"demo": "its shard failed"}))
    if not why or "merged" not in why:
        failures += fail(f"a project both merged and declared missing: {why}")
    why = _refused(lambda: merge.check_sweep(["demo"], {"demo": demo}, arm="full", isolated=False,
                                             missing={"okio": "never planned"}))
    if not why or "not planned" not in why:
        failures += fail(f"a missing project that was never planned: {why}")
    reduced = {name: {**demo, "project": name} for name in merge.REDUCED_ARM[:-1]}
    why = _refused(lambda: merge.check_sweep(list(merge.REDUCED_ARM), reduced, arm="reduced",
                                             isolated=False,
                                             missing={merge.REDUCED_ARM[-1]: "its record job failed"}))
    if not why or "partial arm" not in why:
        failures += fail(f"a reduced arm with a member declared missing: {why}")
    return failures


def case_an_arm_with_no_row_where_a_miss_was_possible_is_refused():
    quiet = {**_recording(), "mutations": [_row(0, narrowed=True), _row(1, broke=True)]}
    why = _refused(lambda: merge.check_sweep(["demo"], {"demo": quiet}, arm="full",
                                             isolated=False))
    return 0 if why and "could have missed" in why else fail(f"an arm that asked nothing: {why}")


def case_the_sweep_says_whether_the_isolated_arm_ran():
    demo = {**_recording(), "mutations": [_row(0, narrowed=True, broke=True)]}
    summary = merge.check_sweep(["demo"], {"demo": demo}, arm="full", isolated=False)
    return 0 if summary.get("isolated_arm") == "not run" else fail(f"summary: {summary}")


def _isolated(root, name, rows, slices=(1,), of=1, arm="isolated", **stamps):
    """A project's paired isolated (or budget) arm as the workflow lays it out beside the shared
    files."""
    header = {**STAMPS, "project": name, **stamps}
    files = [(f"{arm}-recording.json", {**header, "capture_seconds": 30.0, "mutations": []})]
    files += [(f"{arm}-shard-{k}-of-{of}.json", {**_shard(rows, k, of), **header})
              for k in slices]
    for file, data in files:
        with open(os.path.join(root, name, file), "w", encoding="utf-8") as handle:
            json.dump(data, handle)


def _paired(row, narrowed):
    return {**row, "selected_distinct": 1 if narrowed else 5, "selected_seconds": 2.0,
            "decision_outcome": "narrowed" if narrowed else "full-run", "timed": False,
            "ground_truth_from": "paired"}


def case_a_paired_isolated_arm_merges_beside_the_shared_file_with_both_arms_figures():
    shared = [{**_row(i, narrowed=i == 0, broke=i == 0), "selected_seconds": 9.0,
               "decision_outcome": "narrowed" if i == 0 else "full-run"} for i in range(3)]
    shared[0].update(missed=["T::a", "T::b"], order_dependent=["T::a"])
    isolated = [_paired(row, narrowed=True) for row in shared]
    isolated[0].update(missed=["T::a"], order_dependent=["T::a"])
    with tempfile.TemporaryDirectory() as root:
        art, out = os.path.join(root, "art"), os.path.join(root, "out")
        _project(art, "demo", shared)
        _isolated(art, "demo", isolated)
        code, summary = _merge([art, "--planned", "demo", "--arm", "full", "--isolated",
                                "--out", out])
        if code != 0:
            return fail(f"a paired isolated arm was refused: {summary}")
        state = summary["isolated"]["demo"]
        with open(os.path.join(out, "demo.isolated.json"), encoding="utf-8") as handle:
            written = json.load(handle)
    failures = 0
    if state["status"] != "ran" or state["paired_rows"] != 3 or \
            (state["slices_measured"], state["slices"], state["shared_rows"]) != (1, 1, 3):
        failures += fail(f"the arm's state: {state}")
    if state["shared"] != {"rows": 3, "narrowed": 1, "share_median": 1.0, "tests_run": 11, "selected_seconds": 27.0,
                           "recording_seconds": 10.0, "missed": 2, "not_reached": 0, "order_dependent": 1}:
        failures += fail(f"the shared arm's figures: {state['shared']}")
    if state["isolated"] != {"rows": 3, "narrowed": 3, "share_median": None, "tests_run": 3, "selected_seconds": 6.0,
                             "recording_seconds": 30.0, "missed": 1, "not_reached": 0, "order_dependent": 1}:
        failures += fail(f"the isolated arm's figures: {state['isolated']}")
    if [row["index"] for row in written["mutations"]] != [0, 1, 2] or \
            written["baseline_seconds"] != 4.0 or written["paired_with"] != "demo.json":
        failures += fail("the isolated file is not the shared file's rows under its own map")
    return failures


def case_a_shortened_list_that_ends_without_enough_counted_edits_is_named():
    def swept(counting, drawn, target=4):
        return {"narrowed_target": target, "mutations": [
            {**_row(n, narrowed=n < counting, broke=n < counting), "sweep_limit": drawn} for n in range(drawn)]}

    # moshi's own limit is 32, kafka's 10.
    got = merge.short_lists({"moshi": swept(3, 6), "kafka": swept(3, 10), "okhttp": swept(4, 6),
                             "gradle": swept(3, 6, target=None), "absent": swept(3, 6)})
    if got != {"moshi": [6, 32]}:
        return fail(f"the lists that ended short: {got}")
    page = sweep_page.short_list_lines(got)
    return 0 if page and "moshi (6 of 32 edits)" in page[0] and not sweep_page.short_list_lines({}) \
        else fail(f"the page's line: {page}")


def case_a_row_only_asked_counts_its_share_and_no_run_of_either_arm():
    shared = [{**_row(i, narrowed=True, broke=i == 0), "selected_seconds": 9.0,
               "decision_outcome": "narrowed", "decision_included": 3, "decision_rows": 4}
              for i in range(2)]
    ran = {**_paired(shared[0], narrowed=True), "decision_included": 2}
    asked = {**shared[1], "status": "no-effect", "selected_arm_from": "asked",
             "selected_distinct": None, "selected_seconds": None, "decision_included": 1}
    with tempfile.TemporaryDirectory() as root:
        art, out = os.path.join(root, "art"), os.path.join(root, "out")
        _project(art, "demo", shared)
        _isolated(art, "demo", [ran, asked])
        code, summary = _merge([art, "--planned", "demo", "--arm", "full", "--isolated",
                                "--out", out])
    if code != 0:
        return fail(f"an arm with an asked row was refused: {summary}")
    state = summary["isolated"]["demo"]
    got = {arm: [state[arm][field] for field in ("rows", "narrowed", "share_median", "tests_run",
                                                 "selected_seconds")] for arm in ("shared", "isolated")}
    if (state["paired_rows"], state["asked_rows"]) != (2, 1) or got != {
            "shared": [2, 2, 0.75, 1, 9.0], "isolated": [2, 2, 0.375, 1, 2.0]}:
        return fail(f"a row asked beside one that ran: {state}")
    return 0


def case_a_budget_arm_merges_into_its_own_file_apart_from_the_isolated_one():
    shared = [{**_row(i, narrowed=i == 0, broke=i == 0), "selected_seconds": 9.0,
               "decision_outcome": "narrowed" if i == 0 else "full-run"} for i in range(3)]
    with tempfile.TemporaryDirectory() as root:
        art, out = os.path.join(root, "art"), os.path.join(root, "out")
        _project(art, "demo", shared)
        _isolated(art, "demo", [_paired(row, narrowed=True) for row in shared])
        _isolated(art, "demo", [_paired(row, narrowed=False) for row in shared[:2]], arm="budget")
        code, summary = _merge([art, "--planned", "demo", "--arm", "full", "--isolated",
                                "--budget", "--out", out])
        if code != 0:
            return fail(f"a budget arm beside the isolated one was refused: {summary}")
        with open(os.path.join(out, "demo.isolated.json"), encoding="utf-8") as handle:
            isolated = json.load(handle)
        with open(os.path.join(out, "demo.budget.json"), encoding="utf-8") as handle:
            budget = json.load(handle)
    failures = 0
    state = summary["budget"]["demo"]
    if (summary.get("budget_arm"), state["status"], state["paired_rows"]) != ("ran", "ran", 2):
        failures += fail(f"the budget arm's state: {summary.get('budget_arm')}, {state}")
    if state["budget"]["tests_run"] != 10 or state["shared"]["rows"] != 2:
        failures += fail(f"the budget arm's figures: {state}")
    if [r["selected_distinct"] for r in isolated["mutations"]] != [1, 1, 1] or \
            [r["selected_distinct"] for r in budget["mutations"]] != [5, 5]:
        failures += fail("the budget rows were read into the isolated file or the other way")
    return failures


def case_a_maven_project_has_no_budget_arm_and_says_so():
    data, state = merge.merge_isolated({"build_tool": "maven"}, None, [], arm="budget")
    if data is not None or state["status"] != "not run" or "budget" not in state["reason"]:
        return fail(f"a Maven project's budget arm: {state}")
    return 0


def case_a_slice_without_its_isolated_rows_takes_them_out_of_both_arms_figures():
    shared = [{**_row(i, narrowed=i == 0, broke=i == 0), "selected_seconds": 9.0} for i in range(2)]
    merged = {**_recording(), "mutations": shared, "shards": 2}
    recording = {**_recording(), "capture_seconds": 30.0, "mutations": []}
    second = {**_recording(), **_shard([_paired(shared[1], narrowed=True)], 2, 2)}
    data, state = merge.merge_isolated(merged, recording, [second])
    failures = 0
    if state["status"] != "ran" or (state["slices_measured"], state["slices"]) != (1, 2) or \
            (state["paired_rows"], state["shared_rows"]) != (1, 2):
        failures += fail(f"one slice of two: {state}")
    if state["shared"]["rows"] != 1 or state["shared"]["selected_seconds"] != 9.0 or \
            state["isolated"]["rows"] != 1 or [r["index"] for r in data["mutations"]] != [1]:
        failures += fail(f"the figures are not over the rows both arms have: {state}")
    return failures


def case_an_isolated_arm_that_did_not_finish_costs_no_shared_row():
    shared = [_row(i, narrowed=True, broke=i == 0) for i in range(2)]
    with tempfile.TemporaryDirectory() as root:
        art = os.path.join(root, "art")
        for name in ("unrecorded", "half", "stale", "plain", "broken"):
            _project(art, name, shared)
        # A file that is JSON and not a results file.
        with open(os.path.join(art, "broken", "isolated-recording.json"), "w",
                  encoding="utf-8") as f:
            json.dump([], f)
        os.makedirs(os.path.join(root, "alone"))
        _project(os.path.join(root, "alone"), "plain", shared)
        # No recording; a slice short; a recording of another plugin build.
        _isolated(art, "half", shared, slices=())
        os.remove(os.path.join(art, "unrecorded", "shard-1-of-1.json"))
        with open(os.path.join(art, "unrecorded", "accepted.json"), "w", encoding="utf-8") as f:
            json.dump({**_accepted(2, [[0, 1], [1, 2]]), "project": "unrecorded"}, f)
        for k in (1, 2):
            with open(os.path.join(art, "unrecorded", f"shard-{k}-of-2.json"), "w",
                      encoding="utf-8") as f:
                json.dump({**_shard(shared[k - 1:k], k, 2), "project": "unrecorded"}, f)
        _isolated(art, "stale", shared, plugin_commit="p0")
        out = os.path.join(root, "out")
        code, summary = _merge([art, "--planned", "broken", "half", "plain", "stale", "unrecorded",
                                "--arm", "full", "--isolated", "--out", out])
        if code != 0:
            return fail(f"an unfinished isolated arm refused the shared merge: {summary}")
        _, without = _merge([os.path.join(root, "alone"), "--planned", "plain", "--arm", "full",
                             "--out", os.path.join(root, "out-alone")])
        with open(os.path.join(out, "plain.json"), encoding="utf-8") as with_arm, \
                open(os.path.join(root, "out-alone", "plain.json"), encoding="utf-8") as alone:
            same = with_arm.read() == alone.read()
        wrote = [name for name in os.listdir(out) if name.endswith(".isolated.json")]
    failures = 0
    states = summary["isolated"]
    for name, reason in (("unrecorded", "no map"), ("plain", "no map"),
                         ("half", "0 of 1 slices"), ("stale", "plugin_commit"),
                         ("broken", "could not be read")):
        if states[name]["status"] != "did-not-finish" or reason not in states[name]["reason"]:
            failures += fail(f"{name}: {states[name]}")
    if wrote or not same:
        failures += fail(f"an unfinished arm wrote {wrote}, or changed the shared file")
    if summary["isolated_arm"] != "did-not-finish":
        failures += fail(f"a sweep whose isolated arm finished nowhere says: {summary['isolated_arm']}")
    if "isolated" in without or without["isolated_arm"] != "not run":
        failures += fail(f"a run without the arm says of it: {without}")
    return failures


def case_a_maven_project_has_no_isolated_arm_and_says_so():
    merged = {**_recording(), "build_tool": "maven", "mutations": MISS, "shards": 1}
    data, state = merge.merge_isolated(merged, None, [])
    return 0 if data is None and state["status"] == "not run" and "Maven" in state["reason"] \
        else fail(f"a Maven project's isolated arm: {state}")


def case_a_named_set_merges_into_its_own_directory_and_refuses_another_sets_shard():
    import tempfile
    failures = 0
    rows = [_row(i, narrowed=True, broke=True) for i in range(2)]
    named = {"target_shapes": "recall-arm"}
    other = {**_shard(rows[1:], 2, 2), **named, "target_shapes": "default"}
    why = _refused(lambda: merge.merge_project({**_recording(), **named},
                                               {**_accepted(2, [[0, 1], [1, 2]]), **named},
                                               [{**_shard(rows[:1], 1, 2), **named}, other]))
    if not why or "target_shapes" not in why:
        failures += fail(f"a shard drawn from another set was merged: {why}")
    with tempfile.TemporaryDirectory() as tmp:
        artifacts = os.path.join(tmp, "art", "p")
        os.makedirs(artifacts)
        for name, data in (("recording.json", {**_recording(), **named, "project": "p"}),
                           ("accepted.json", {**_accepted(2, [[0, 2]]), **named, "project": "p"}),
                           ("shard-1-of-1.json", {**_shard(rows, 1, 1), **named, "project": "p"})):
            with open(os.path.join(artifacts, name), "w", encoding="utf-8") as handle:
                json.dump(data, handle)
        out = os.path.join(tmp, "results")
        code = merge.main([os.path.join(tmp, "art"), "--planned", "p", "--arm", "full", "--out", out])
        if code != 0 or not os.path.isfile(os.path.join(out, "recall-arm", "p.json")):
            failures += fail(f"a named set's merge did not land in its own directory (exit {code})")
        if os.path.exists(os.path.join(out, "p.json")):
            failures += fail("a named set's merge wrote the default set's file")
        if not os.path.isfile(os.path.join(out, "recall-arm", "sweep.json")) or \
                os.path.exists(os.path.join(out, "sweep.json")):
            failures += fail("a named set's sweep summary is not beside its files")
    return failures


def _project(root, name, rows, **stamps):
    """One project's artifacts as the workflow lays them out: a recording, its list, one shard."""
    header = {**STAMPS, "project": name, **stamps}
    os.makedirs(os.path.join(root, name))
    for file, data in (("recording.json", {**_recording(), **header}),
                       ("accepted.json", {**_accepted(len(rows), [[0, len(rows)]]), **header}),
                       ("shard-1-of-1.json", {**_shard(rows, 1, 1), **header})):
        with open(os.path.join(root, name, file), "w", encoding="utf-8") as handle:
            json.dump(data, handle)


def _earlier(root, merged, missing, arm="full"):
    """An earlier sweep's unpacked release: its projects' artifacts and its summary."""
    previous = os.path.join(root, "previous")
    for name, rows in merged.items():
        _project(os.path.join(previous, "art"), name, rows)
    os.makedirs(os.path.join(previous, "merged"))
    with open(os.path.join(previous, "merged", "sweep.json"), "w", encoding="utf-8") as handle:
        json.dump({"arm": arm, "projects": sorted(merged), "missing": missing}, handle)
    return previous


def _merge(argv):
    """`merge.main`'s exit code, and the summary it printed or the refusal it wrote."""
    out, err = io.StringIO(), io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        code = merge.main(argv)
    return code, json.loads(out.getvalue()) if code == 0 else err.getvalue()


def _completion(root, planned, missing=(), arm="full", completes=True):
    argv = [os.path.join(root, "art"), "--planned", *planned, "--arm", arm,
            "--out", os.path.join(root, "out")]
    for entry in missing:
        argv += ["--missing", entry]
    if completes:
        argv += ["--completes", os.path.join(root, "previous")]
    return _merge(argv)


MISS = [_row(0, narrowed=True, broke=True)]
QUIET = [_row(0, narrowed=True)]


def case_a_run_that_merges_the_projects_an_earlier_sweep_lacked_completes_it():
    failures = 0
    with tempfile.TemporaryDirectory() as root:
        _earlier(root, {"okio": MISS}, {"demo": "its record job failed"})
        _project(os.path.join(root, "art"), "demo", MISS, plugin_commit="p2")
        code, summary = _completion(root, ["demo"])
        if code != 0:
            return fail(f"a completion was refused: {summary}")
        if summary["projects"] != ["demo", "okio"] or summary["missing"] != {}:
            failures += fail(f"the completed sweep: {summary}")
        if summary.get("plugin_commits") != ["p1", "p2"]:
            failures += fail(f"the plugin commits of both runs: {summary.get('plugin_commits')}")
        for name in ("demo", "okio", "sweep"):
            if not os.path.isfile(os.path.join(root, "out", f"{name}.json")):
                failures += fail(f"the completed sweep wrote no {name}.json")
    return failures


def case_a_completion_is_judged_by_the_union_not_by_its_own_rows():
    """A re-run of a project or two can hold no row where a miss was possible; the sweep it
    completes does."""
    failures = 0
    with tempfile.TemporaryDirectory() as root:
        _earlier(root, {"okio": MISS}, {"demo": "its record job failed"})
        _project(os.path.join(root, "art"), "demo", QUIET)
        code, why = _completion(root, ["demo"], completes=False)
        if code == 0 or "could have missed" not in why:
            failures += fail(f"the re-run alone was not refused for its rows: {why}")
        code, summary = _completion(root, ["demo"])
        if code != 0 or summary.get("miss_possible_rows") != 1:
            failures += fail(f"the completed sweep: {summary}")
    return failures


def case_a_project_still_missing_keeps_the_earlier_reason_unless_this_run_gives_one():
    failures = 0
    with tempfile.TemporaryDirectory() as root:
        _earlier(root, {"okio": MISS}, {"demo": "its record job failed",
                                        "kafka": "its shard found no map"})
        _project(os.path.join(root, "art"), "demo", MISS)
        code, summary = _completion(root, ["demo"])
        if code != 0 or summary.get("missing") != {"kafka": "its shard found no map"}:
            failures += fail(f"kafka, not re-run: {summary}")
        code, summary = _completion(root, ["demo", "kafka"], ["kafka=its record job failed"])
        if code != 0 or summary.get("missing") != {"kafka": "its record job failed"}:
            failures += fail(f"kafka, re-run and failed again: {summary}")
        code, why = _completion(root, ["demo", "kafka"])
        if code == 0 or "no output" not in why or "kafka" not in why:
            failures += fail(f"kafka, re-run with no output and not declared: {why}")
    return failures


def case_a_completion_redoes_a_merged_project_whose_arm_measured_nothing_as_a_whole():
    """Every file and entry of a redone project comes from the completion; one whose arms all
    measured stays refused; one that fails again keeps the earlier merge and its entries."""
    failures = 0
    for arm_entry, status in (("isolated", "not-measured"), ("budget", "expected"), ("budget", "by-design")):
        with tempfile.TemporaryDirectory() as root:
            previous = _earlier(root, {"okio": MISS, "demo": MISS}, {})
            path = os.path.join(previous, "merged", "sweep.json")
            with open(path, encoding="utf-8") as handle:
                earlier = json.load(handle)
            entry = merge._entry("okio", arm_entry, "2/3", status, "slice-failed", "stalled")
            with open(path, "w", encoding="utf-8") as handle:
                json.dump({**earlier, "not_measured": [entry]}, handle)
            _project(os.path.join(root, "art"), "okio", MISS, plugin_commit="p2")
            code, summary = _completion(root, ["okio"])
            if status == "by-design":
                if code == 0 or "already merged okio" not in summary:
                    failures += fail(f"a merged project skipped by design only was re-run: {summary}")
                continue
            if code != 0 or summary["projects"] != ["demo", "okio"] or summary["not_measured"]:
                failures += fail(f"a redone project: {code}, {summary}")
                continue
            with open(os.path.join(root, "out", "okio.json"), encoding="utf-8") as handle:
                if json.load(handle).get("plugin_commit") != "p2":
                    failures += fail("the redone project's file is the earlier run's")
            # Failed again: the earlier merge and what it did not measure stand.
            shutil.rmtree(os.path.join(root, "art", "okio"))
            code, summary = _completion(root, ["okio"], ["okio=its record job failed"])
            if code != 0 or summary["projects"] != ["demo", "okio"] or summary["missing"] \
                    or _unmeasured(summary) != [("okio", arm_entry, "2/3", status,
                                                 "slice-failed", "stalled")]:
                failures += fail(f"a redone project that failed again: {code}, {summary}")
            # Left no output and not declared: still the earlier merge, its gap kept.
            code, summary = _completion(root, ["okio"])
            if code != 0 or [e["project"] for e in summary["not_measured"]] != ["okio"]:
                failures += fail(f"a redone project that left nothing: {code}, {summary}")
            # Its files replace the earlier ones whole, so it runs every arm the earlier run did.
            _project(os.path.join(root, "art"), "okio", MISS, plugin_commit="p2")
            with open(path, "w", encoding="utf-8") as handle:
                json.dump({**earlier, "not_measured": [entry], "isolated": {}}, handle)
            code, why = _completion(root, ["okio"])
            if code == 0 or "without the isolated arm" not in why:
                failures += fail(f"a redo without the arm the earlier sweep measured: {why}")
    return failures


def case_a_completion_that_is_not_the_same_measurement_or_not_a_completion_is_refused():
    failures = 0
    for what, art, planned, arm, needle in (
            ("another selector", {"demo": {"selector_digest": "s2"}}, ["demo"], "full",
             "selector_digest"),
            ("another grammar", {"demo": {"grammar_digest": "g2"}}, ["demo"], "full",
             "grammar_digest"),
            ("another arm", {"demo": {}}, ["demo"], "reduced", "the earlier sweep is the full arm"),
            ("a project merged by both", {"demo": {}, "okio": {}}, ["demo", "okio"], "full",
             "already merged okio"),
            ("a project the earlier run did not plan", {"demo": {}, "moshi": {}},
             ["demo", "moshi"], "full", "did not plan moshi")):
        with tempfile.TemporaryDirectory() as root:
            _earlier(root, {"okio": MISS}, {"demo": "its record job failed"})
            for name, stamps in art.items():
                _project(os.path.join(root, "art"), name, MISS, **stamps)
            code, why = _completion(root, planned, arm=arm)
            if code == 0 or needle not in why:
                failures += fail(f"{what}: {why}")
    with tempfile.TemporaryDirectory() as root:
        os.makedirs(os.path.join(root, "previous", "merged"))
        _project(os.path.join(root, "art"), "demo", MISS)
        code, why = _completion(root, ["demo"])
        if code == 0 or "sweep.json" not in why:
            failures += fail(f"an earlier release with no summary: {why}")
    return failures


def _outcome(root, name, stem, status, cause=None, detail=None):
    """An arm's outcome file as a project's job writes it."""
    folder = os.path.join(root, name, "arms")
    os.makedirs(folder, exist_ok=True)
    with open(os.path.join(folder, f"{stem}.json"), "w", encoding="utf-8") as handle:
        json.dump({"arm": stem.split("-")[0], "status": status, "cause": cause,
                   "cause_detail": detail}, handle)


def _unmeasured(summary):
    return [(e["project"], e["arm"], e["slice"], e["status"], e["cause"], e["cause_detail"])
            for e in summary["not_measured"]]


def case_an_arm_that_measured_nothing_is_named_with_the_cause_its_job_wrote():
    shared = [_row(i, narrowed=True, broke=True) for i in range(2)]
    with tempfile.TemporaryDirectory() as root:
        art = os.path.join(root, "art")
        for name in ("okio", "moshi"):
            _project(art, name, shared)
        # okio: the budget recording failed; the isolated arm lost its second slice to the clock.
        _outcome(art, "okio", "budget", "not-measured", "recording-failed",
                 "exit 1: REFUSING: the pick holds no class")
        _outcome(art, "okio", "isolated", "ran")
        os.remove(os.path.join(art, "okio", "shard-1-of-1.json"))
        with open(os.path.join(art, "okio", "accepted.json"), "w", encoding="utf-8") as f:
            json.dump({**_accepted(2, [[0, 1], [1, 2]]), "project": "okio"}, f)
        for k in (1, 2):
            with open(os.path.join(art, "okio", f"shard-{k}-of-2.json"), "w",
                      encoding="utf-8") as f:
                json.dump({**_shard(shared[k - 1:k], k, 2), "project": "okio"}, f)
        _isolated(art, "okio", shared[:1], slices=(1,), of=2)
        _outcome(art, "okio", "isolated-1-of-2", "ran")
        _outcome(art, "okio", "isolated-2-of-2", "not-measured", "out-of-time",
                 "no time left in the job")
        # moshi: no file says anything of its isolated arm, nor of its budget arm.
        code, summary = _merge([art, "--planned", "moshi", "okio", "--arm", "full", "--isolated",
                                "--budget", "--out", os.path.join(root, "out")])
    if code != 0:
        return fail(f"a sweep with unmeasured arms was refused: {summary}")
    wanted = [("moshi", "isolated", None, "not-measured", "no-outcome",
               "the isolated recording left no map"),
              ("moshi", "budget", None, "not-measured", "no-outcome",
               "the budget recording left no map"),
              ("okio", "isolated", "2/2", "not-measured", "out-of-time", "no time left in the job"),
              ("okio", "budget", None, "not-measured", "recording-failed",
               "exit 1: REFUSING: the pick holds no class")]
    got = _unmeasured(summary)
    return 0 if got == wanted else fail(f"not measured: {got}")


@contextlib.contextmanager
def _project_files(**files):
    """`merge`'s project files for a while: one text per project."""
    kept = merge.BENCH
    with tempfile.TemporaryDirectory() as root:
        os.makedirs(os.path.join(root, "projects"))
        for name, text in files.items():
            with open(os.path.join(root, "projects", f"{name}.toml"), "w", encoding="utf-8") as handle:
                handle.write(text)
        merge.BENCH = root
        try:
            yield
        finally:
            merge.BENCH = kept


def case_only_a_marked_project_s_budget_recording_that_ran_out_of_time_is_expected():
    failures = 0
    marked = 'budget_recording_may_lack = "too long"\n'
    for text, arm, cause, status in (
            (marked, "budget", "too-few-minutes", "expected"), (marked, "budget", "out-of-time", "expected"),
            ("", "budget", "too-few-minutes", "not-measured"), (marked, "budget", "recording-failed", "not-measured"),
            (marked, "budget", "upload-failed", "not-measured"),
            (marked, "isolated", "out-of-time", "not-measured")):
        with tempfile.TemporaryDirectory() as root, _project_files(okio=text):
            art = os.path.join(root, "art")
            _project(art, "okio", MISS)
            for each in ("isolated", "budget"):
                if each != arm:
                    _isolated(art, "okio", MISS, arm=each)
            _outcome(art, "okio", arm, "not-measured", cause, "3 minutes left")
            code, summary = _merge([art, "--planned", "okio", "--arm", "full", "--isolated", "--budget",
                                    "--out", os.path.join(root, "out")])
        if code or [(e["arm"], e["status"], e.get("expected_because")) for e in summary["not_measured"]] != [
                (arm, status, "too long" if status == "expected" else None)]:
            failures += fail(f"{text!r}, {arm} {cause}: {summary}")
        recorded = ["okio"] if text and arm != "budget" else []
        if summary.get("budget_recorded") != recorded:
            failures += fail(f"{text!r}, {arm} {cause}: recorded all the same {summary.get('budget_recorded')}")
    # Recorded, and a slice of it out of time: that is no recording that lacks.
    entry = merge._entry("okio", "budget", "2/4", "not-measured", "out-of-time", None)
    with _project_files(okio=marked):
        if merge.expected([entry]) != [entry]:
            failures += fail("a slice that ran out of time is expected")
    return failures


def case_a_clean_build_is_known_only_when_nothing_but_the_listed_classes_failed():
    failures = 0
    listed = '[first_build_known_failures]\n"p.A" = "why a"\n"p.B" = "why b"\n'
    own = {"status": "fails-only-with-yoriwake", "phase": "tests", "cause": "There were failing tests",
           "seconds": {"with": 1.0, "without": 1.0, "again": 1.0}}
    both = lambda *tests: {"with": list(tests), "again": list(tests)}  # noqa: E731
    for what, text, record, known in (
            ("one listed class", listed, {"failed_tests": both("p.A::x")}, {"p.A": "why a"}),
            ("the other, by a nested class", listed, {"failed_tests": both("p.B$Nested::x")}, {"p.B": "why b"}),
            ("one in each build", listed, {"failed_tests": {"with": ["p.A::x"], "again": ["p.B::y"]}},
             {"p.A": "why a", "p.B": "why b"}),
            ("a third class beside them", listed, {"failed_tests": {"with": ["p.A::x"], "again": ["p.A::x", "p.C::z"]}},
             None),
            ("a class whose name starts alike", listed, {"failed_tests": both("p.AB::x")}, None),
            ("another project", "", {"failed_tests": both("p.A::x")}, None),
            ("a build whose failures were not read", listed, {"failed_tests": {"with": ["p.A::x"], "again": None}}, None),
            ("a build that says nothing of its failures", listed, {"failed_tests": {"with": ["p.A::x"]}}, None),
            ("no name at all", listed, {}, None),
            ("a build that failed before its tests", listed, {"phase": "before-tests", "failed_tests": both("p.A::x")},
             None)):
        with _project_files(okio=text):
            got = merge.judged_first_build("okio", {**own, **record})
        wanted = ("fails-only-with-yoriwake", None) if known is None else ("known-failures-with-yoriwake", known)
        if (got["status"], got.get("known_because")) != wanted:
            failures += fail(f"{what}: {got}")
    # The classes the corpus lists, and no other.
    files = os.path.join(merge.BENCH, "projects")
    named = {name: merge.project_key(name[:-len(".toml")], merge.KNOWN_FAILURES) for name in os.listdir(files)
             if name.endswith(".toml")}
    if {name: sorted(known) for name, known in named.items() if known} != {"spring-framework.toml": [
            "org.springframework.beans.PropertyDescriptorUtilsPropertyResolutionTests",
            "org.springframework.beans.factory.support.ConstructorResolverAotTests"]}:
        failures += fail("the project files list other known failures")
    return failures


def case_a_declared_project_is_named_once_per_planned_arm_with_the_cause_written_for_it():
    with tempfile.TemporaryDirectory() as root:
        art = os.path.join(root, "art")
        _project(art, "okio", MISS)
        _isolated(art, "okio", MISS)
        os.makedirs(os.path.join(art, "kafka"))
        _outcome(art, "ktlint", "shared", "not-measured", "record-failed",
                 "Central answered 429 for the plugin's publish")
        _outcome(art, "ktlint", "isolated", "not-measured", "record-failed",
                 "Central answered 429 for the plugin's publish")
        _outcome(art, "detekt", "shared-2-of-3", "not-measured", "slice-failed", "exit 1: boom")
        _outcome(art, "detekt", "isolated-1-of-3", "ran")
        code, summary = _merge([art, "--planned", "okio", "kafka", "ktlint", "detekt", "--arm",
                                "full", "--isolated", "--out", os.path.join(root, "out"),
                                "--missing", "kafka=its record job failed",
                                "--missing", "ktlint=its record job failed",
                                "--missing", "detekt=shard(s) 2 of 3 failed"])
    if code != 0:
        return fail(f"a sweep with declared projects was refused: {summary}")
    wanted = [("detekt", "shared", "2/3", "not-measured", "slice-failed", "exit 1: boom"),
              ("detekt", "isolated", None, "not-measured", "no-outcome", "shard(s) 2 of 3 failed"),
              ("kafka", "shared", None, "not-measured", "no-outcome", "its record job failed"),
              ("kafka", "isolated", None, "not-measured", "no-outcome", "its record job failed"),
              ("ktlint", "shared", None, "not-measured", "record-failed",
               "Central answered 429 for the plugin's publish"),
              ("ktlint", "isolated", None, "not-measured", "record-failed",
               "Central answered 429 for the plugin's publish")]
    got = _unmeasured(summary)
    return 0 if got == wanted else fail(f"not measured: {got}")


def case_a_maven_project_s_arms_are_skipped_by_design_and_a_complete_sweep_names_nothing():
    with tempfile.TemporaryDirectory() as root:
        art = os.path.join(root, "art")
        _project(art, "demo-maven", MISS, build_tool="maven")
        _project(art, "okio", MISS)
        _isolated(art, "okio", MISS)
        _isolated(art, "okio", MISS, arm="budget")
        _outcome(art, "demo-maven", "budget", "by-design", "maven",
                 "demo-maven is a Maven project, which has no isolated-capture budget")
        code, summary = _merge([art, "--planned", "demo-maven", "okio", "--arm", "full",
                                "--isolated", "--budget", "--out", os.path.join(root, "out")])
    if code != 0:
        return fail(f"a sweep with a Maven project was refused: {summary}")
    got = _unmeasured(summary)
    wanted = [("demo-maven", "isolated", None, "by-design", "maven",
               "a Maven project, which has no isolated capture"),
              ("demo-maven", "budget", None, "by-design", "maven",
               "demo-maven is a Maven project, which has no isolated-capture budget")]
    return 0 if got == wanted else fail(f"not measured: {got}")


def case_an_empty_budget_pick_is_one_entry_by_design_and_a_slice_of_no_paired_rows_is_a_failure():
    """The record job writes an empty pick once for the project, with its recording uploaded and no
    budget slice; an isolated slice whose shared slice gave no ground truth is still a failure."""
    with tempfile.TemporaryDirectory() as root:
        art = os.path.join(root, "art")
        _project(art, "okio", MISS)
        _isolated(art, "okio", MISS)
        _isolated(art, "okio", MISS, slices=(), arm="budget")
        _outcome(art, "okio", "budget", "by-design", "empty-pick", "picked no test class")
        argv = [art, "--planned", "okio", "--arm", "full", "--isolated", "--budget",
                "--out", os.path.join(root, "out")]
        code, summary = _merge(argv)
        if code != 0 or _unmeasured(summary) != [
                ("okio", "budget", None, "by-design", "empty-pick", "picked no test class")]:
            return fail(f"an empty pick: {code}, {summary}")
        os.remove(os.path.join(art, "okio", "isolated-shard-1-of-1.json"))
        _outcome(art, "okio", "isolated-1-of-1", "not-measured", "no-paired-rows",
                 "no paired rows: the paired results hold 1 row(s), 1 stalled")
        code, summary = _merge(argv)
        statuses = [(e[1], e[3], e[4]) for e in _unmeasured(summary)] if code == 0 else summary
        if statuses != [("isolated", "not-measured", "no-paired-rows"),
                        ("budget", "by-design", "empty-pick")]:
            return fail(f"a slice of no paired rows: {statuses}")
    return 0


def case_the_replay_arm_names_projects_without_a_file_and_those_not_replayed_for_a_fault():
    failures = 0
    with tempfile.TemporaryDirectory() as root:
        art = os.path.join(root, "art")
        for name in ("okio", "moshi", "demo"):
            _project(art, name, MISS)
        _outcome(art, "moshi", "replay", "not-measured", "replay-failed", "the step failed")
        figure = os.path.join(root, "commit-replay.json")
        with open(figure, "w", encoding="utf-8") as handle:
            json.dump({"missing": ["kafka", "moshi", "okio"],
                       "not_replayed": {"demo": "no upstream history",
                                        "detekt": "the map was captured at another commit"}},
                      handle)
        argv = [art, "--planned", "demo", "moshi", "okio", "--arm", "full",
                "--out", os.path.join(root, "out"), "--commit-replay", figure]
        code, summary = _merge(argv)
        wanted = [("demo", "replay", None, "by-design", "not-replayed", "no upstream history"),
                  ("moshi", "replay", None, "not-measured", "replay-failed", "the step failed"),
                  ("okio", "replay", None, "not-measured", "no-outcome", "no replay file")]
        if code != 0 or _unmeasured(summary) != wanted:
            failures += fail(f"the replay arm: {code}, {summary}")
        os.remove(figure)
        code, summary = _merge(argv)
        if code != 0 or [(e[0], e[4]) for e in _unmeasured(summary)] != [
                ("demo", "replay-failed"), ("moshi", "replay-failed"), ("okio", "replay-failed")]:
            failures += fail(f"a figure that was not merged: {code}, {summary}")
        code, summary = _merge(argv[:-2])
        if code != 0 or summary["not_measured"] != []:
            failures += fail(f"a run that replayed nothing names: {summary}")
    return failures


def case_a_first_build_is_kept_and_a_project_broken_by_itself_is_no_failure():
    own = {"status": "fails-only-with-yoriwake", "phase": "before-tests", "cause": "no jar"}
    with tempfile.TemporaryDirectory() as root:
        art = os.path.join(root, "art")
        _project(art, "okio", MISS)
        _project(art, "moshi", MISS)
        path = os.path.join(art, "okio", "recording.json")
        with open(path, encoding="utf-8") as handle:
            recording = json.load(handle)
        with open(path, "w", encoding="utf-8") as handle:
            json.dump({**recording, "first_build": own}, handle)
        for arm in ("shared", "isolated"):
            _outcome(art, "kafka", arm, "project-broken", "fails-without-yoriwake", "no such task")
        code, summary = _merge([art, "--planned", "okio", "moshi", "kafka", "--missing",
                                "kafka=it fails its own build without yoriwake too", "--arm",
                                "full", "--isolated", "--out", os.path.join(root, "out")])
        if code != 0:
            return fail(f"a sweep without a broken project was refused: {summary}")
        failures = 0
        if summary["first_builds"] != {"okio": own}:
            failures += fail(f"the first builds: {summary['first_builds']}")
        broken = [e for e in _unmeasured(summary) if e[0] == "kafka"]
        if broken != [("kafka", arm, None, "project-broken", "fails-without-yoriwake",
                       "no such task") for arm in ("shared", "isolated")]:
            failures += fail(f"the broken project's arms: {broken}")
    return failures


def case_a_completion_keeps_what_the_earlier_sweep_did_not_measure_of_projects_it_did_not_rerun():
    failures = 0
    with tempfile.TemporaryDirectory() as root:
        previous = _earlier(root, {"okio": MISS}, {"demo": "its record job failed",
                                                   "kafka": "its record job failed"})
        path = os.path.join(previous, "merged", "sweep.json")
        with open(path, encoding="utf-8") as handle:
            earlier = json.load(handle)
        entries = [merge._entry(name, "shared", None, "not-measured", "record-failed", "429")
                   for name in ("demo", "kafka")]
        with open(path, "w", encoding="utf-8") as handle:
            json.dump({**earlier, "not_measured": entries}, handle)
        _project(os.path.join(root, "art"), "demo", MISS)
        code, summary = _completion(root, ["demo"])
        if code != 0 or [e["project"] for e in summary["not_measured"]] != ["kafka"]:
            failures += fail(f"a completion: {code}, {summary}")
        # A sweep written before the list: its missing projects stand in for it.
        with open(path, "w", encoding="utf-8") as handle:
            json.dump(earlier, handle)
        code, summary = _completion(root, ["demo"])
        if code != 0 or _unmeasured(summary) != [
                ("kafka", "shared", None, "not-measured", "no-outcome", "its record job failed")]:
            failures += fail(f"a completion of an older sweep: {code}, {summary}")
    return failures


def case_one_sweep_measured_under_two_selectors_is_refused():
    demo = {**_recording(), "mutations": MISS}
    okio = {**demo, "project": "okio", "selector_digest": "s2"}
    why = _refused(lambda: merge.check_sweep(["demo", "okio"], {"demo": demo, "okio": okio},
                                             arm="full", isolated=False))
    if not why or "selector_digest" not in why or "s2 (okio)" not in why:
        return fail(f"two selectors in one sweep: {why}")
    summary = merge.check_sweep(["demo", "okio"],
                                {"demo": demo, "okio": {**okio, "selector_digest": "s1",
                                                        "plugin_commit": "p2"}},
                                arm="full", isolated=False)
    return 0 if summary["plugin_commits"] == ["p1", "p2"] else fail(f"two commits: {summary}")


def case_a_sweep_of_both_build_tools_merges_and_two_maven_plugins_do_not():
    demo = {**_recording(), "mutations": MISS}
    maven = {**demo, "project": "demo-maven", "build_tool": "maven", "maven_digest": "m1"}
    failures = 0
    try:
        merge.check_sweep(["demo", "demo-maven"], {"demo": demo, "demo-maven": maven},
                          arm="full", isolated=False)
    except merge.Refused as refused:
        failures += fail(f"a sweep of one Gradle and one Maven project was refused: {refused}")
    other = {**maven, "project": "other-maven", "maven_digest": "m2"}
    why = _refused(lambda: merge.check_sweep(
        ["demo-maven", "other-maven"], {"demo-maven": maven, "other-maven": other},
        arm="full", isolated=False))
    if not why or "maven_digest" not in why:
        failures += fail(f"two Maven plugins in one sweep: {why}")
    return failures


def _missing(position, missed, order_dependent=(), forced=False):
    """A row that broke its tests and missed `missed`, narrowed unless `forced`."""
    return {**_row(position, narrowed=not forced), "full_failures": max(len(missed), 1),
            "missed": list(missed), "order_dependent": list(order_dependent)}


def case_the_recall_block_splits_the_missed_into_order_dependent_and_other():
    merged = {"demo": {**_recording(), "mutations": [
                  _missing(0, ["T::a", "T::b"], ["T::a"]),
                  {**_missing(1, []), "full_failures": 3, "undetermined": ["T::u"],
                   "shared_key": ["T::k"]}]},
              "okio": {**_recording(), "mutations": [_missing(0, ["U::a"], ["U::other"])]}}
    recall = merge.check_sweep(["demo", "okio"], merged, arm="full", isolated=False)["recall"]
    # A name in `order_dependent` that is not missed takes nothing from the other misses.
    want = {"changes": 3, "induced": 6, "missed": 3, "order_dependent": 1, "other": 2,
            "undetermined": 2, "not_reached": 0}
    return 0 if recall == want else fail(f"the recall block: {recall}")


def case_tests_a_timed_out_build_did_not_reach_are_in_neither_figure():
    """Three selected and unreached, one left out: the one is missed and at risk, the three are neither.
    A change whose every failure was unreached could miss nothing."""
    rows = [{**_missing(0, ["T::left"]), "full_failures": 4, "not_reached": ["T::a", "T::b", "T::c"]},
            {**_missing(1, []), "full_failures": 2, "not_reached": ["T::a", "T::b"]}]
    got = merge.recall(rows)
    if (got["changes"], got["induced"], got["missed"], got["other"], got["not_reached"]) != (1, 1, 1, 1, 5):
        return fail(f"the recall block over unreached tests: {got}")
    figures = merge.arm_figures({"mutations": rows}, {run.row_key(row) for row in rows})
    return 0 if (figures["missed"], figures["not_reached"]) == (1, 5) else fail(f"the arm's figures: {figures}")


def case_a_forced_row_s_failures_are_not_among_the_failures_induced():
    merged = {"demo": {**_recording(), "mutations": [_missing(0, ["T::a"], ["T::a"])]},
              "okio": {**_recording(), "mutations": [_missing(0, [], forced=True)] * 2}}
    recall = merge.check_sweep(["demo", "okio"], merged, arm="full", isolated=False)["recall"]
    return 0 if (recall["changes"], recall["induced"], recall["missed"], recall["other"]) == \
        (1, 1, 1, 0) else fail(f"the recall block over forced rows: {recall}")


def case_a_completion_s_recall_block_covers_both_runs_projects():
    failures = 0
    with tempfile.TemporaryDirectory() as root:
        _earlier(root, {"okio": [_missing(0, ["U::a"], ["U::a"])]}, {"demo": "its job failed"})
        _project(os.path.join(root, "art"), "demo", [_missing(0, ["T::a"])])
        code, summary = _completion(root, ["demo"])
        if code != 0:
            return fail(f"a completion was refused: {summary}")
        recall = summary.get("recall") or {}
        if (recall.get("missed"), recall.get("order_dependent"), recall.get("other")) != (2, 1, 1):
            failures += fail(f"the completed sweep's recall block: {recall}")
    return failures


def _induced(position, test, target=None, ran_but_passed=None):
    return {"target": target or f"src/A{position}.java::body::{position}", "induced": [test],
            "ran_but_passed": ran_but_passed}


def case_a_test_failing_on_three_files_and_passing_once_in_the_selected_arm_is_unstable():
    failures = 0
    flaky = [_induced(0, "T::x", ran_but_passed=["T::x"]), _induced(1, "T::x", ran_but_passed=[]),
             _induced(2, "T::x")]
    if merge.unstable(flaky) != ["T::x"]:
        failures += fail(f"three files, passed once: {merge.unstable(flaky)}")
    two_files = flaky[:2] + [_induced(2, "T::x", target="src/A1.java::constant::C")]
    if merge.unstable(two_files):
        failures += fail(f"two targets of one file are one file: {merge.unstable(two_files)}")
    never = [_induced(i, "T::x", ran_but_passed=[]) for i in range(4)]
    if merge.unstable(never):
        failures += fail(f"four files, never passed in the selected arm: {merge.unstable(never)}")
    # A row that did not measure `ran_but_passed` counts toward the files, never as the pass.
    unmeasured = [_induced(0, "T::x", ran_but_passed=["T::x"])] + [
        _induced(i, "T::x") for i in (1, 2)]
    if merge.unstable(unmeasured) != ["T::x"] or merge.unstable(unmeasured[1:]):
        failures += fail("a row with no `ran_but_passed` counted as a pass or not as a file")
    # A revert or commit replay is a change of its own: three of them are three changes, not one.
    for kind in ("revert", "commit"):
        commits = [_induced(i, "T::x", target=f"{kind}::{sha}", ran_but_passed=["T::x"])
                   for i, sha in enumerate(("a1b2c3", "d4e5f6", "0718aa"))]
        if merge.unstable(commits) != ["T::x"]:
            failures += fail(f"three {kind} rows count as one change: {merge.unstable(commits)}")
    return failures


def case_an_unstable_test_that_is_missed_stays_missed():
    rows = [{**_missing(0, ["T::x"], ["T::x"]), "induced": ["T::x"]},
            *[{**_missing(i, []), "induced": ["T::x"], "ran_but_passed": ["T::x"]}
              for i in (1, 2)]]
    summary = merge.check_sweep(["demo"], {"demo": {**_recording(), "mutations": rows}},
                                arm="full", isolated=False)
    failures = 0
    if summary["unstable"] != {"demo": ["T::x"]}:
        failures += fail(f"the flagged tests: {summary['unstable']}")
    recall = summary["recall"]
    if (recall["missed"], recall["order_dependent"], recall["other"], recall["induced"]) != \
            (1, 1, 0, 3):
        failures += fail(f"a flagged test changed the recall block: {recall}")
    return failures


def case_the_ordered_runs_are_a_figure_of_their_own_and_move_no_other():
    """With `--ordered` the figure is beside the sweep's others, which read the same rows as without."""
    plain = [{**_row(i, narrowed=True, broke=True), "decision_outcome": "narrowed"} for i in range(2)]
    rows = [{**row, "ordered": {"status": "ran", "order": "fail-fast", "seconds": 3.0,
                                "first_failure_seconds": {"default": 4.0, "ordered": 1.0},
                                "not_shown": ["p.A::a"]}} for row in plain]
    got = {}
    for name, shared, flags in (("off", plain, []), ("on", rows, ["--ordered"])):
        with tempfile.TemporaryDirectory() as root:
            _project(os.path.join(root, "art"), "demo", shared)
            code, got[name] = _merge([os.path.join(root, "art"), "--planned", "demo", "--arm", "full",
                                      *flags, "--out", os.path.join(root, "out")])
        if code:
            return fail(f"ordered runs {name}: refused, {got[name]}")
    failures = 0
    figure = got["on"].pop("ordered", None)
    if not figure or (figure["timed_rows"], figure["ratio_median"]) != (2, 0.25) \
            or figure["not_shown"] != {"demo": [[row["target"], ["p.A::a"]] for row in rows]}:
        failures += fail(f"the ordered runs' figure: {figure}")
    if got["on"] != got["off"]:
        failures += fail(f"the ordered runs moved the sweep's other figures: {got}")
    # A completion that asks for none still sums the rows it joins.
    with tempfile.TemporaryDirectory() as root:
        _project(os.path.join(root, "art"), "demo", rows)
        _, summary = _merge([os.path.join(root, "art"), "--planned", "demo", "--arm", "full", "--out",
                             os.path.join(root, "out")])
    if summary.get("ordered") != figure:
        failures += fail(f"rows with ordered runs in a merge not asked for them: {summary.get('ordered')}")
    return failures


def test_merge():
    failures = 0
    for name, case in sorted(globals().items()):
        if name.startswith("case_"):
            print(name)
            failures += case()
    assert failures == 0, f"{failures} check(s) failed"


if __name__ == "__main__":
    test_merge()
    print("ok")
