"""Tests for `history_set.py`: the list's checks, the kind of a commit, and the picks.

Git fixtures in a temporary directory, one commit per kind.

    python3 bench/test_history_set.py
"""

import os
import shutil
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import history_set as hs  # noqa: E402
from test_revert import Repo  # noqa: E402

MAIN = "lib/src/main/java/com/example"
TEST = "lib/src/test/java/com/example"
KT = "lib/src/main/kotlin"
SHA = "a" * 40


def java(name, body="int f() { return 1; }"):
    return f"package com.example;\n\npublic class {name} {{\n    {body}\n}}\n"


def fixture():
    root = os.path.join(tempfile.mkdtemp(prefix="history-set-"), "repo")
    repo = Repo(root)
    repo.commit("base", {
        f"{MAIN}/Leaf.java": java("Leaf"), f"{MAIN}/Hub.java": java("Hub"),
        f"{MAIN}/Api.java": "package com.example;\n\npublic interface Api {\n    int f();\n}\n",
        f"{MAIN}/Limits.java": java("Limits", "static final int MAX = 1;"),
        f"{TEST}/LeafTest.java": java("LeafTest"),
        f"{KT}/a/Moved.kt": "package a\n\nclass Moved\n",
        "lib/src/main/resources/app.properties": "a=1\n",
        "pom.xml": "<project>\n  <version>1.0</version>\n"
                   "  <dependency><version>2.3.4</version></dependency>\n</project>\n",
        "README.md": "hello\n", "Makefile": "all:\n"})
    repo.commit("test-only", {f"{TEST}/LeafTest.java": java("LeafTest", "int g() { return 2; }")})
    repo.commit("docs-only", {"README.md": "hello again\n", "docs/guide.md": "guide\n"})
    repo.commit("dependency-bump", {"pom.xml": "<project>\n  <version>1.0</version>\n"
                                               "  <dependency><version>2.3.5</version></dependency>"
                                               "\n</project>\n"})
    repo.commit("build-script", {"pom.xml": "<project>\n  <version>1.0</version>\n"
                                            "  <dependency><version>2.4.0</version></dependency>\n"
                                            "  <packaging>jar</packaging>\n</project>\n"})
    repo.commit("resource", {"lib/src/main/resources/app.properties": "a=2\n"})
    repo.write(f"{KT}/b/Moved.kt", "package b\n\nclass Moved\n")
    repo.commit("kotlin-move", {f"{KT}/a/Moved.kt": None})
    repo.commit("constant", {f"{MAIN}/Limits.java": java("Limits", "static final int MAX = 2;")})
    repo.commit("interface", {f"{MAIN}/Api.java": "package com.example;\n\npublic interface Api {"
                                                  "\n    int f();\n    int g();\n}\n"})
    repo.commit("leaf", {f"{MAIN}/Leaf.java": java("Leaf", "int f() { return 2; }"),
                         f"{TEST}/LeafTest.java": java("LeafTest", "int g() { return 3; }")})
    repo.commit("hub-and-leaf", {f"{MAIN}/Leaf.java": java("Leaf", "int f() { return 3; }"),
                                 f"{MAIN}/Hub.java": java("Hub", "int f() { return 3; }")})
    repo.commit("unknown", {"Makefile": "all: x\n"})
    repo.commit("leaf-and-docs", {f"{MAIN}/Leaf.java": java("Leaf", "int f() { return 5; }"),
                                  "README.md": "leaf\n"})
    repo.commit("resource-and-main", {f"{MAIN}/Leaf.java": java("Leaf", "int f() { return 6; }"),
                                      "lib/src/main/resources/app.properties": "a=3\n"})
    repo.write(f"{KT}/c/Moved.kt", "package c\n\nclass Moved\n")
    repo.commit("move-and-constant", {f"{KT}/b/Moved.kt": None,
                                      f"{MAIN}/Limits.java": java("Limits", "static final int MAX = 3;")})
    repo.commit("test-and-docs", {f"{TEST}/LeafTest.java": java("LeafTest", "static final int N = 1;"),
                                  "README.md": "tests\n"})
    repo.commit("logger", {f"{MAIN}/Leaf.java": java("Leaf", "static final Logger LOG = Logger.get();")})
    repo.write("lib/src/main/java/com/other/Limits.java",
               java("Limits", "static final int MAX = 3;").replace("com.example", "com.other"))
    repo.commit("java-move", {f"{MAIN}/Limits.java": None})
    repo.commit("main-and-build", {f"{MAIN}/Leaf.java": java("Leaf", "int f() { return 4; }"),
                                   "pom.xml": "<project/>\n"})
    return repo


REACH = {"com.example.Leaf": 0.02, "com.example.Hub": 0.5, "com.example.Limits": 0.01,
         "com.other.Limits": 0.01}


def test_each_commit_classifies_as_its_kind():
    repo = fixture()
    try:
        got = {name: hs.classify(repo.root, repo.shas[name], REACH.get)
               for name in repo.shas if name != "base"}
        assert got == {"test-only": "test-only", "docs-only": "docs-only",
                       "dependency-bump": "dependency-bump", "build-script": "build-script",
                       "resource": "resource", "kotlin-move": "kotlin-move",
                       "constant": "constant-or-interface", "interface": "constant-or-interface",
                       "leaf": "leaf-body", "hub-and-leaf": "central-class", "unknown": None,
                       "leaf-and-docs": "leaf-body", "resource-and-main": None,
                       "move-and-constant": None, "test-and-docs": None,
                       "logger": "leaf-body", "java-move": "leaf-body", "main-and-build": None}, got
        # A body change without a map, or between the thresholds, is no candidate.
        assert hs.classify(repo.root, repo.shas["leaf"]) is None
        assert hs.classify(repo.root, repo.shas["leaf"], {"com.example.Leaf": 0.1}.get) is None
        # A class no test executed is not leaf code: selection would skip everything for free.
        assert hs.classify(repo.root, repo.shas["leaf"], {"com.example.Leaf": 0}.get) is None
    finally:
        shutil.rmtree(os.path.dirname(repo.root), ignore_errors=True)


def write(text):
    handle = tempfile.NamedTemporaryFile("w", suffix=".toml", delete=False)
    handle.write(text)
    handle.close()
    return handle.name


def entry(**fields):
    base = {"project": "demo", "commit": SHA, "kind": "leaf-body", "why": "drawn", "added": "0.11"}
    base.update(fields)
    return "[[entry]]\n" + "".join(f'{k} = "{v}"\n' for k, v in base.items() if v is not None)


def test_the_list_refuses_a_bad_entry_and_keeps_a_retired_one():
    path = write('seed = "1"\n' + entry() + entry(commit="b" * 40, retired="0.12: gone"))
    header, entries = hs.load(path)
    assert header["seed"] == "1" and len(entries) == 2
    assert [e["commit"] for e in hs.active(entries)] == [SHA]
    for bad, said in ((entry(kind="refactor"), "is not one of"), (entry(why=None), "no why"),
                      (entry(commit="abc"), "full sha"), (entry() + entry(), "listed twice"),
                      (entry(retired=""), "retired without")):
        try:
            hs.load(write(bad))
        except ValueError as error:
            assert said in str(error), error
        else:
            raise AssertionError(f"accepted: {bad}")


def candidate(project, n, kind, at_risk=0):
    return {"project": project, "commit": f"{n:040x}", "kind": kind, "at_risk": at_risk}


def test_picks_take_at_risk_pairs_first_and_reproduce_from_the_seed():
    pool = [candidate("p", n, "leaf-body") for n in range(10)] + \
           [candidate("p", 20, "leaf-body", at_risk=2)] + \
           [candidate("q", n, "test-only", at_risk=1) for n in range(30, 35)]
    first = hs.draw(pool, "46149947162")
    assert first == hs.draw(list(reversed(pool)), "46149947162")
    assert first["leaf-body"][0]["commit"] == f"{20:040x}" and len(first["leaf-body"]) == 2
    assert len(first["test-only"]) == hs.AT_RISK
    assert first["kotlin-move"] == []
    others = {tuple(c["commit"] for c in hs.draw(pool, seed)["leaf-body"]) for seed in "abcdefgh"}
    assert len(others) > 1


def test_only_measured_pairs_are_candidates():
    history = {"projects": {"p": {"rows": [
        {"sha": "1" * 40, "outcome": "measured", "at_risk": ["T::a"]},
        {"sha": "2" * 40, "outcome": "excluded", "reason": "budget"}]}}}
    got = hs.pool_candidates(history, lambda project, sha: "leaf-body")
    assert got == [{"project": "p", "commit": "1" * 40, "kind": "leaf-body", "at_risk": 1}]
    assert hs.pool_candidates(history, lambda project, sha: "leaf-body", red={"1" * 40}) == []
    flaky = {"projects": {"p": {"rows": [{"sha": "3" * 40, "outcome": "measured",
                                          "at_risk": ["T::a"], "flaky": ["T::a"]}]}}}
    assert hs.pool_candidates(flaky, lambda project, sha: "leaf-body")[0]["at_risk"] == 0


def test_an_addition_keeps_its_reason_and_stands_outside_the_draw():
    picks = hs.draw([candidate("p", 1, "resource")], "5")
    kinds = {f"{9:040x}": "test-only"}
    added = hs.added_entries([["q", f"{9:040x}", 'forced "before"'], ["q", f"{8:040x}", "why"]],
                             lambda project, sha: kinds.get(sha), {f"{1:040x}"})
    text = hs.draft(picks, seed="5", source="h", release="0.11", maps={}, added=added)
    _, entries = hs.load(write(text))
    assert [(e["kind"], e["why"], e.get("outside_draw")) for e in entries if e["project"] == "q"] \
        == [("test-only", 'forced "before"', True), ("unclassified", "why", True)]
    assert [e.get("outside_draw") for e in entries if e["project"] == "p"] == [None]


def test_an_addition_is_refused_malformed_or_already_listed():
    sha = f"{1:040x}"
    for additions, drawn, message in (([["q", "abc", "r"]], (), "not PROJECT:SHA:REASON"),
                                      ([["q", sha, " "]], (), "not PROJECT:SHA:REASON"),
                                      ([["q", sha]], (), "not PROJECT:SHA:REASON"),
                                      ([["q", sha, "r"]], {sha}, "already in the list"),
                                      ([["q", sha, "r"], ["q", sha, "r"]], (), "already in")):
        try:
            hs.added_entries(additions, lambda project, commit: None, drawn)
        except ValueError as error:
            assert message in str(error), error
        else:
            raise AssertionError(f"accepted {additions}")


def test_only_an_addition_may_be_unclassified():
    entry = f'[[entry]]\nproject = "p"\ncommit = "{1:040x}"\nkind = "unclassified"\n' \
            f'why = "w"\nadded = "0.11"\n'
    try:
        hs.load(write(entry))
    except ValueError as error:
        assert "kind 'unclassified'" in str(error)
    else:
        raise AssertionError("a drawn entry was unclassified")
    assert hs.load(write(entry + "outside_draw = true\n"))[1][0]["outside_draw"] is True


def test_red_commits_come_from_the_project_files():
    directory = tempfile.mkdtemp(prefix="history-set-red-")
    try:
        with open(os.path.join(directory, "p.toml"), "w") as handle:
            handle.write('[[history_red]]\ncommit = "' + "1" * 40 + '"\nwhy = "fails"\n')
        assert hs.red_commits(["p", "absent"], directory) == {"1" * 40}
    finally:
        shutil.rmtree(directory, ignore_errors=True)


def test_reruns_mark_at_risk_pairs_and_refuse_an_unknown_sha():
    pool = [candidate("p", 1, "resource", 2), candidate("p", 2, "resource", 1),
            candidate("p", 3, "resource")]
    hs.mark_reruns(pool, recurs=[f"{1:040x}"], did_not_recur=[f"{2:040x}"])
    assert pool[0]["recurs"] and pool[0]["at_risk"] == 2
    assert pool[1]["did_not_recur"] and pool[1]["at_risk"] == 0
    text = hs.draft(hs.draw(pool[:2], "7"), seed="7", source="h", release="0.11", maps={})
    assert "failing again alone" in text and "not taken first" in text
    for bad in ([f"{3:040x}"], ["abc"]):
        try:
            hs.mark_reruns([candidate("p", 3, "resource")], did_not_recur=bad)
        except ValueError as error:
            assert "not an at-risk candidate" in str(error)
        else:
            raise AssertionError(f"accepted {bad}")


def test_the_draft_names_its_seed_maps_and_missing_kinds_and_loads():
    picks = hs.draw([candidate("p", 1, "resource"), candidate("p", 2, "resource", 1)], "42")
    text = hs.draft(picks, seed="42", source="history.json", release="0.11",
                    maps={"p": "c" * 40})
    path = write(text)
    header, entries = hs.load(path)
    assert header["seed"] == "42" and header["maps"] == {"p": "c" * 40}
    assert "resource" not in header["missing"] and "kotlin-move" in header["missing"]
    assert [e["why"].split(":")[0] for e in entries] == ["at risk", "drawn (seed 42)"]
    assert "not yet re-run alone" in entries[0]["why"]
    passed = dict(candidate("p", 3, "docs-only"), did_not_recur=True)
    text = hs.draft(hs.draw([passed], "42"), seed="42", source="h", release="0.11", maps={})
    assert "passed alone, so it is not taken first" in text


if __name__ == "__main__":
    for name, case in sorted(globals().items()):
        if name.startswith("test_"):
            case()
    print("ok")
