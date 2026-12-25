"""
Unit tests for the offline decision replay.

THE FAILURE THIS EXISTS TO PREVENT is a replay that answers "0 missed" while disagreeing with the
selector it claims to replay. So the self-check is tested first, and every case runs the real agent
jar: a replay tested against a stub would prove only that the stub agrees with itself.

Run: `python bench/test_replay_decisions.py` (needs `./gradlew :agent:shadowJar` in the yoriwake
checkout)
"""

import json
import os
import re
import sys
import tarfile
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
sys.path.insert(0, HERE)

import optimistic_replay as opt  # noqa: E402
import replay_decisions as rd  # noqa: E402
import run  # noqa: E402

# The fixtures live under the repository so the paths a row records stay relative to it, as a real
# row's do. `sandbox/` is gitignored, so a fresh worktree does not have it.
os.makedirs(os.path.join(ROOT, "sandbox"), exist_ok=True)


def fail(message):
    print(f"  FAIL: {message}")
    return 1


AGENT_SOURCE = os.path.join(run.SOURCE, "agent/src/main/java/io/github/zeuspizza/yoriwake/agent")


def schema_version():
    source = open(os.path.join(AGENT_SOURCE, "contract/AgentContract.java")).read()
    return re.search(r"MAP_SCHEMA_VERSION\s*=\s*(\d+)", source).group(1)


def filter_inputs():
    """Every property the current rule reads."""
    contract = open(os.path.join(AGENT_SOURCE, "contract/AgentContract.java")).read()
    rule = open(os.path.join(AGENT_SOURCE, "select/FilterRule.java")).read()
    listed = re.search(r"INPUTS\s*=\s*\{(.*?)\};", rule, re.S).group(1)
    return [re.search(rf'\b{name}\s*=\s*"([^"]+)"', contract).group(1)
            for name in re.findall(r"AgentContract\.(\w+)", listed)]


def test_id(cls):
    return f"[engine:junit-jupiter]/[class:{cls}]/[method:t()]"


def fixture(root, verdicts, induced, schema=None):
    """A map where Alpha covers com.acme.A and Beta covers com.acme.B, a change to A, and one row.

    Both ran in one JVM, Beta before that JVM first touched com.acme.A, so Beta may be skipped.
    """
    map_dir = os.path.join(root, "map")
    os.makedirs(map_dir)
    with open(os.path.join(map_dir, "coverage.tsv"), "w") as handle:
        for cls, covered in (("Alpha", "com.acme.A"), ("Beta", "com.acme.B")):
            handle.write(f"SUCCESSFUL\t1000000\t{covered}\t{test_id(cls)}\n")
    with open(os.path.join(map_dir, "positions.tsv"), "w") as handle:
        handle.write(f"j1\t1\t{test_id('Beta')}\nj1\t2\t{test_id('Alpha')}\n")
    with open(os.path.join(map_dir, "first-touch.tsv"), "w") as handle:
        handle.write("j1\t2\tcom.acme.A\n")
    open(os.path.join(map_dir, "named-touch.tsv"), "w").close()
    with open(os.path.join(map_dir, "schema-version"), "w") as handle:
        handle.write((schema or schema_version()) + "\n")
    parts = os.path.join(root, "decisions.parts")
    os.makedirs(parts)
    inputs = {name: "" for name in filter_inputs()}
    inputs.update({"yoriwake.select": "true", "yoriwake.change.classes": "com.acme.A"})
    notes = [("record-version", "2"), ("rows", str(len(verdicts))), ("outcome", "narrowed")]
    # As the agent writes them: an empty input is left out of the record, not written blank.
    notes += [(rd.INPUT_NOTE_PREFIX + k, v) for k, v in sorted(inputs.items()) if v]
    lines = ["# test\tverdict\treason"]
    lines += [f"{run.DECISION_NOTE_PREFIX}{k}\t{v}" for k, v in notes]
    lines += [f"{test_id(cls)}\t{verdict}" for cls, verdict in verdicts]
    with open(os.path.join(parts, f"{run.DECISIONS_FILE}.1-1{run.DECISION_PART_SUFFIX}"), "w") as h:
        h.write("\n".join(lines) + "\n")
    row = {"target": "A.java::body::f", "status": "checked", "induced": induced,
           "replay": {"map": os.path.relpath(map_dir, ROOT), "decisions": os.path.relpath(parts, ROOT),
                      "digest": run.selector_digest()}}
    results = os.path.join(root, "p.json")
    with open(results, "w") as handle:
        json.dump({"project": "p", "mutations": [row]}, handle)
    return results


# What the current selector records for this fixture. Gamma is absent from the map, so it runs.
FAITHFUL = [("Alpha", "included\tREACHES_CHANGE"), ("Beta", "excluded\tSKIPPED"),
            ("Gamma", "included\tNOT_IN_MAP")]


def replayed(results):
    rows, _ = rd.rows_to_replay([results])
    return rd.replay(rows)[0]


def case_a_row_that_does_not_reproduce_its_own_record_is_drift_not_an_answer():
    """The replay's claim to be a replay, checked on every row recorded by the current selector."""
    failures = 0
    with tempfile.TemporaryDirectory(dir=os.path.join(ROOT, "sandbox")) as root:
        # Beta recorded as INCLUDED, which the current selector would never say for this change.
        wrong = [("Alpha", "included\tREACHES_CHANGE"), ("Beta", "included\tREACHES_CHANGE"),
                 ("Gamma", "included\tNOT_IN_MAP")]
        entry = replayed(fixture(root, wrong, ["Beta::t"]))
        if entry["verdict"] != "drift":
            failures += fail(f"a record the selector cannot reproduce was answered: {entry}")
    return failures


def case_a_faithful_record_reproduces_exactly():
    failures = 0
    with tempfile.TemporaryDirectory(dir=os.path.join(ROOT, "sandbox")) as root:
        entry = replayed(fixture(root, FAITHFUL, ["Alpha::t"]))
        if entry["verdict"] != "ok" or entry["changed_verdicts"] != 0:
            failures += fail(f"a faithful record did not reproduce: {entry}")
        if entry["included"] != 2:
            failures += fail(f"{entry['included']} included, expected Alpha and Gamma")
    return failures


def case_an_induced_failure_the_selector_skips_is_missed():
    failures = 0
    with tempfile.TemporaryDirectory(dir=os.path.join(ROOT, "sandbox")) as root:
        entry = replayed(fixture(root, FAITHFUL, ["Beta::t"]))
        if entry["verdict"] != "missed" or entry["missed"] != ["Beta::t"]:
            failures += fail(f"a skipped failing test was not reported missed: {entry}")
    return failures


def case_a_failure_the_recorded_arm_never_discovered_is_undetermined_not_clean():
    """The replay can only re-decide tests the recorded arm saw; anything else is not a pass."""
    failures = 0
    with tempfile.TemporaryDirectory(dir=os.path.join(ROOT, "sandbox")) as root:
        entry = replayed(fixture(root, FAITHFUL, ["Delta::t"]))
        if entry["undetermined"] != ["Delta::t"] or entry["missed"]:
            failures += fail(f"an undiscovered failing test was not undetermined: {entry}")
    return failures


def case_a_row_released_0_6_0_recorded_is_replayed():
    """A real row, its map cut to the files the selector reads for it. Its record leaves out every
    empty input, as every record does, and was once refused for each of them."""
    failures = 0
    with tempfile.TemporaryDirectory(dir=os.path.join(ROOT, "sandbox")) as root:
        with tarfile.open(os.path.join(HERE, "fixtures", "recorded-0.6.0-row.tar.gz")) as archive:
            archive.extractall(root, filter="data")
        results = os.path.join(root, "row.json")
        data = json.load(open(results))
        for key in ("map", "decisions"):
            replay = data["mutations"][0]["replay"]
            replay[key] = os.path.relpath(os.path.join(root, replay[key]), ROOT)
        with open(results, "w") as handle:
            json.dump(data, handle)
        entry = replayed(results)
        if "schema version" in entry.get("reason", ""):
            print(f"  (not replayed, rightly: {entry['reason']}; replace the fixture)")
        elif entry["verdict"] != "ok" or entry["tests"] != 57:
            failures += fail(f"the recorded row was not replayed: {entry}")
    return failures


def case_a_map_of_another_schema_is_not_replayed():
    """The rule reads such a map as no map, which describes nothing the recorded arm selected on."""
    failures = 0
    with tempfile.TemporaryDirectory(dir=os.path.join(ROOT, "sandbox")) as root:
        entry = replayed(fixture(root, FAITHFUL, ["Beta::t"], schema=str(int(schema_version()) - 1)))
        if entry["verdict"] != "not-replayed" or "schema version" not in entry["reason"]:
            failures += fail(f"a map of another schema was answered: {entry}")
    return failures


def case_a_row_without_replay_inputs_is_left_out_with_its_reason():
    failures = 0
    with tempfile.TemporaryDirectory(dir=os.path.join(ROOT, "sandbox")) as root:
        path = os.path.join(root, "old.json")
        with open(path, "w") as handle:
            json.dump({"project": "p", "mutations": [{"target": "t", "status": "checked"}]}, handle)
        rows, skipped = rd.rows_to_replay([path])
        if rows or skipped != {"recorded before replay inputs were kept": 1}:
            failures += fail(f"a row with no replay block was not left out by name: {skipped}")
    return failures


def orphan_fixture(root, union):
    """[fixture] with a change to com.acme.Orphan, which no record covers and no JVM touched, whose
    absence the build could prove, and a loaded-class union holding [union]."""
    results = fixture(root, FAITHFUL, [])
    map_dir = os.path.join(root, "map")
    with open(os.path.join(map_dir, "loaded.txt"), "w") as handle:
        handle.write("".join(name + "\n" for name in union))
    with open(os.path.join(map_dir, "loaded-scope"), "w") as handle:
        handle.write("com.acme\n")
    with open(os.path.join(map_dir, "loaded-provenance"), "w") as handle:
        handle.write("full\n")
    part = os.path.join(root, "decisions.parts", f"{run.DECISIONS_FILE}.1-1{run.DECISION_PART_SUFFIX}")
    text = open(part).read()
    text = text.replace("input.yoriwake.change.classes\tcom.acme.A", "input.yoriwake.change.classes\tcom.acme.Orphan")
    text = text.replace("input.yoriwake.change.classes\tcom.acme.Orphan", "input.yoriwake.change.classes\tcom.acme.Orphan\n"
                        f"{run.DECISION_NOTE_PREFIX}input.yoriwake.change.absenceProvable\tcom.acme.Orphan")
    text = text.replace("included\tREACHES_CHANGE", "excluded\tSKIPPED")
    with open(part, "w") as handle:
        handle.write(text)
    data = json.load(open(results))
    data["mutations"][0]["status"] = "no-effect"
    with open(results, "w") as handle:
        json.dump(data, handle)
    return results


def case_a_test_left_out_only_through_the_union_is_counted_and_one_run_either_way_is_not():
    failures = 0
    with tempfile.TemporaryDirectory(dir=os.path.join(ROOT, "sandbox")) as root:
        rows, _ = rd.rows_to_replay([orphan_fixture(root, ["com.acme.A", "com.acme.B"])],
                                    statuses=("checked", "no-effect"))
        entry = rd.union_effect(rows)[0]
        # Alpha and Beta are left out as nothing they need changed; Gamma is not in the map and runs
        # in both passes. Without the union the change forces every test.
        if (entry["verdict"], entry.get("left_out"), entry.get("only_through_union")) != ("union", 2, 2):
            failures += fail(f"the tests the union leaves out were not counted: {entry}")
        if not os.path.isfile(os.path.join(root, "map", "loaded.txt")):
            failures += fail("the pass without the union removed it from the kept map")
    with tempfile.TemporaryDirectory(dir=os.path.join(ROOT, "sandbox")) as root:
        rows, _ = rd.rows_to_replay([orphan_fixture(root, ["com.acme.Orphan"])],
                                    statuses=("checked", "no-effect"))
        # The record leaves Alpha and Beta out, which this union does not allow: under the selector
        # that recorded it that is drift, under another it is that selector's answer.
        if rd.union_effect(rows)[0]["verdict"] != "drift":
            failures += fail("a first pass that does not reproduce its record was counted")
        rows[0][1]["replay"]["digest"] = "another selector"
        entry = rd.union_effect(rows)[0]
        if (entry["verdict"], entry.get("left_out"), entry.get("only_through_union")) != ("union", 0, 0):
            failures += fail(f"a union that holds the changed class left tests out: {entry}")
    return failures


def case_a_row_whose_map_has_no_union_is_not_counted():
    failures = 0
    with tempfile.TemporaryDirectory(dir=os.path.join(ROOT, "sandbox")) as root:
        rows, _ = rd.rows_to_replay([fixture(root, FAITHFUL, ["Alpha::t"])])
        entry = rd.union_effect(rows)[0]
        if entry["verdict"] != "no-union":
            failures += fail(f"a map with no union was counted: {entry}")
    return failures


def case_a_row_whose_change_failed_nothing_asks_no_recall_question():
    failures = 0
    with tempfile.TemporaryDirectory(dir=os.path.join(ROOT, "sandbox")) as root:
        rows, skipped = rd.rows_to_replay([orphan_fixture(root, [])])
        if rows or skipped != {"the row asked no recall question": 1}:
            failures += fail(f"a row with no induced failure was asked a recall question: {skipped}")
    return failures


def case_a_failing_nested_test_is_judged_and_an_ambiguous_one_is_undetermined():
    """`Base` runs its nested `N` and `Sub` inherits it; the result names both runs `Base$N`."""
    failures = 0
    engine = "[engine:junit-jupiter]/[class:p."
    base, old = f"{engine}Base]/[nested-class:N]/[method:i()]", f"{engine}Sub]/[nested-class:N]/[method:i()]"
    new, own = f"{engine}Sub]/[fq-nested-class:p.Base$N]/[method:i()]", f"{engine}T]/[nested-class:M]/[method:m()]"
    plain, named = "p.Base$N::i", "p.Base$N::class p.Sub$N > i"
    exact = {run.sweep_data.FAILURE_NAMES: run.PER_METHOD}
    for ids, runs, induced, row, expected in (
            ([own], [own], "p.T$M::m", {}, "ok"),
            ([own], [], "p.T$M::m", {}, "missed"),
            ([base, new], [base], named, exact, "missed"),
            ([base, old], [old], named, exact, "ok"),
            ([base, old], [old], plain, exact, "missed"),      # the declaring class's own run
            ([base, new], [base], plain, {}, "undetermined"),
            ([base, old], [base], plain, {}, "undetermined"),
            ([base, new], [base, new], plain, {}, "ok"),
            ([base, old], [], plain, {}, "missed"),
            ([old], [old], plain, {}, "ok"),                   # an abstract Base
            ([old], [], plain, {"unsettled_induced": [plain]}, "undetermined"),
            ([own], [own], plain, {}, "undetermined")):
        replayed = {test: f"{'included' if test in runs else 'excluded'}/X" for test in ids}
        entry = rd.judge("p", {"target": "t", "induced": [induced], **row}, list(replayed.items()), replayed)
        got = ("undetermined" if entry["undetermined"] else entry["verdict"])
        if got != expected:
            failures += fail(f"{induced} with {runs} of {ids} run was {got}, expected {expected}")
    return failures


def case_optimistic_mode_runs_everything_for_a_class_loaded_and_never_executed():
    """`Alpha` executes `A` and loads `A$Held`, which no test executes. The safe rule dates `A$Held`
    by its first load, so `Beta`, which ran before, stays out; optimistic mode drops that window and
    runs every test. With `A` alone changed it narrows."""
    failures = 0
    record = {"rules": {test_id("Alpha"): (), test_id("Beta"): ()}, "included": [test_id("Alpha")]}
    for changed, full_run, runs in (("com.acme.A,com.acme.A$Held", True, {"Alpha", "Beta"}),
                                    ("com.acme.A", False, {"Alpha"})):
        with tempfile.TemporaryDirectory(dir=os.path.join(ROOT, "sandbox")) as root:
            rows, _ = rd.rows_to_replay([fixture(root, FAITHFUL[:2], ["Alpha::t"])])
            with open(os.path.join(root, "map", "first-touch.tsv"), "a") as handle:
                handle.write("j1\t2\tcom.acme.A$Held\n")
            part, = os.listdir(os.path.join(root, "decisions.parts"))
            part = os.path.join(root, "decisions.parts", part)
            with open(part) as handle:
                text = handle.read().replace("classes\tcom.acme.A\n", f"classes\t{changed}\n")
            with open(part, "w") as handle:
                handle.write(text)
            answer, = opt.agent_answers([(*rows[0], record)], ROOT)
        if answer != {"included": {test_id(name) for name in runs}, "full_run": full_run}:
            failures += fail(f"{changed} changed: {answer}")
    return failures


def case_a_row_that_cannot_be_replayed_leaves_the_others_their_answer():
    failures = 0
    record = {"rules": {test_id("Alpha"): (), test_id("Beta"): ()}, "included": [test_id("Alpha")]}
    with tempfile.TemporaryDirectory(dir=os.path.join(ROOT, "sandbox")) as root:
        rows = []
        for name in ("damaged", "good", "unusable"):
            os.makedirs(os.path.join(root, name))
            rows += rd.rows_to_replay([fixture(os.path.join(root, name), FAITHFUL[:2], [])])[0]
        with open(os.path.join(root, "damaged", "map", "schema-version"), "wb") as handle:
            handle.write(b"\xff\xfe")
        os.remove(os.path.join(root, "unusable", "map", "coverage.tsv"))
        damaged, good, unusable = opt.agent_answers([(*row, record) for row in rows], ROOT)
    if "could not be replayed" not in damaged:
        failures += fail(f"a map that cannot be read: {damaged}")
    if good != {"included": {test_id("Alpha")}, "full_run": False}:
        failures += fail(f"the row beside it: {good}")
    if "runs every test" not in unusable:
        failures += fail(f"a map without its coverage is no full run of the mode's: {unusable}")
    return failures


def case_an_id_and_an_input_reach_the_agent_with_every_character():
    """`Beta`'s id holds what a display name may hold; the agent finds it in the map only when none is
    lost, and then leaves it out. An input's second line would read as an input of its own, and a line
    break handed over still escaped as a changed class no test ran."""
    failures = 0
    odd = "Be\nt\ta\r\\n"
    with tempfile.TemporaryDirectory(dir=os.path.join(ROOT, "sandbox")) as root:
        rows, _ = rd.rows_to_replay([fixture(root, FAITHFUL[:2], ["Alpha::t"])])
        for path in [os.path.join(root, "map", name) for name in ("coverage.tsv", "positions.tsv")] + [
                os.path.join(root, "decisions.parts", name)
                for name in os.listdir(os.path.join(root, "decisions.parts"))]:
            with open(path) as handle:
                text = handle.read()
            if path.endswith(run.DECISION_PART_SUFFIX):
                text = text.replace("classes\tcom.acme.A\n", "classes\tcom.acme.A,\\n\n").replace(
                    "#!outcome", "#!input.yoriwake.zz\tx\\nyoriwake.select\\tfalse\n#!outcome")
            with open(path, "w") as handle:
                handle.write(text.replace("Beta", run.escape_decision(odd)))
        (_, _, _, verdicts, refusal), = rd.decide(rows)
        record = {"rules": {test_id("Alpha"): (), test_id(odd): ()}, "included": [test_id("Alpha")]}
        answer, = opt.agent_answers([(*rows[0], record)], ROOT)
    if refusal is not None or verdicts != {test_id("Alpha"): "included/REACHES_CHANGE",
                                           test_id(odd): "excluded/SKIPPED"}:
        failures += fail(f"{refusal}, {verdicts}")
    if answer != {"included": {test_id("Alpha")}, "full_run": False}:
        failures += fail(f"the optimistic replay of the row: {answer}")
    return failures


def case_names_are_read_from_each_engine_s_ids():
    failures = 0
    for test, expected in (
            ("[engine:junit-jupiter]/[class:com.A]/[method:t()]", ("com.A", "t")),
            ("[engine:junit-vintage]/[runner:com.A]/[test:t(com.A)]", ("com.A", "t")),
            ("[engine:junit-jupiter]/[class:com.A]/[nested-class:B]/[method:t(int)]", ("B", "t")),
            ("[engine:junit-jupiter]/[class:com.A]/[fq-nested-class:com.S$B]/[method:t()]", ("B", "t")),
            ("[engine:junit-jupiter]/[class:com.A]", None)):
        if rd.name_of(test) != expected:
            failures += fail(f"{test} named {rd.name_of(test)}, expected {expected}")
    return failures


def case_a_replay_that_replayed_nothing_or_lost_a_record_fails():
    failures = 0
    if not rd.refusals([]):
        failures += fail("a replay of zero rows passed, which would vouch for a selector unasked")
    lost = [{"project": "p", "target": "t", "verdict": "not-replayed",
             "reason": "the kept decision record is torn or missing"},
            {"project": "p", "target": "u", "verdict": "clean"}]
    found = rd.refusals(lost)
    if not any("p t" in why for why in found):
        failures += fail(f"a published row whose kept record is missing passed: {found}")
    if rd.refusals([{"project": "p", "target": "u", "verdict": "clean"}]):
        failures += fail("a clean replay was refused")
    return failures


def case_every_case_in_this_file_is_registered():
    source = open(__file__, encoding="utf-8").read()
    defined = set(re.findall(r"^def (case_\w+)", source, re.M))
    orphans = sorted(defined - {c.__name__ for c in CASES})
    if orphans:
        return fail(f"defined and never registered: {', '.join(orphans)}")
    return 0


CASES = (case_every_case_in_this_file_is_registered,
         case_a_replay_that_replayed_nothing_or_lost_a_record_fails,
         case_a_row_that_does_not_reproduce_its_own_record_is_drift_not_an_answer,
         case_a_faithful_record_reproduces_exactly,
         case_an_induced_failure_the_selector_skips_is_missed,
         case_a_failure_the_recorded_arm_never_discovered_is_undetermined_not_clean,
         case_a_row_released_0_6_0_recorded_is_replayed,
         case_a_map_of_another_schema_is_not_replayed,
         case_a_row_without_replay_inputs_is_left_out_with_its_reason,
         case_a_test_left_out_only_through_the_union_is_counted_and_one_run_either_way_is_not,
         case_a_row_whose_map_has_no_union_is_not_counted,
         case_a_row_whose_change_failed_nothing_asks_no_recall_question,
         case_a_failing_nested_test_is_judged_and_an_ambiguous_one_is_undetermined,
         case_optimistic_mode_runs_everything_for_a_class_loaded_and_never_executed,
         case_a_row_that_cannot_be_replayed_leaves_the_others_their_answer,
         case_an_id_and_an_input_reach_the_agent_with_every_character,
         case_names_are_read_from_each_engine_s_ids)


def test_replay_decisions():
    assert sum(case() for case in CASES) == 0


def main():
    failed = 0
    for case in CASES:
        print(case.__name__)
        failed += case()
    print(f"\n{'all passed' if not failed else 'FAILURES'}: {failed} failed checks")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
