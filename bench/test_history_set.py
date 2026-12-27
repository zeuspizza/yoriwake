"""Tests for `history_set.py`: the list's checks, the kind of a commit, and the picks.

Git fixtures in a temporary directory, one commit per kind.

    python3 bench/test_history_set.py
"""

import hashlib
import os
import shutil
import sys
import tempfile
from collections import Counter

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


def pool(counts, reach=(), seconds=None, maven=(), repositories=None, red=(), kept=()):
    """A `Draw` over `counts`, `{(project, kind): commits}`; every sha is the project's own."""
    commits, kinds = {}, {}
    for (project, kind), count in counts.items():
        for n in range(count):
            sha = hashlib.sha1(f"{project} {kind} {n}".encode()).hexdigest()
            commits.setdefault(project, set()).add(sha)
            kinds[project, sha] = (hs.UNMAPPED if kind in (*hs.BODY_KINDS, "body")
                                   and project not in reach else kind)
    names = set(commits) | {e["project"] for e in kept}
    known = {n: hs.Project((repositories or {}).get(n, n), n in maven, set(red)) for n in names}
    paces = {n: (seconds or {}).get(n, 60) for n in names}
    return lambda seed="7": hs.Draw(list(kept), known=known, commits=commits, seconds=paces,
                                    kinds=kinds, seed=seed)


def held(project, n, kind, **fields):
    return {"project": project, "commit": f"{n:040x}", "kind": kind, **fields}


# Enough projects for every quota: each required group's, and nine more with every kind.
EVERY = [f"p{n}" for n in range(9)]
NAMED = ("spring-security", "spring-petclinic", "duckduckgo-android", "okio")
FULL = {**{(p, kind): 3 for p in EVERY for kind in hs.KINDS},
        **{(p, kind): 1 for p in NAMED for kind in ("resource", "docs-only", "test-only")}}


def refusal(draw):
    try:
        draw.run()
    except hs.NoPick as error:
        return str(error)
    raise AssertionError("the draw met every quota")


def test_the_draw_meets_every_quota_and_reproduces_from_the_seed():
    draw = pool(FULL, reach=EVERY)
    picks, retired = draw().run()
    assert not retired and Counter(p["kind"] for p in picks) == hs.WANTED, picks
    assert max(Counter(p["project"] for p in picks).values()) <= hs.CAP
    assert len({p["commit"] for p in picks}) == len(picks)
    assert {"spring-security", "spring-petclinic", "duckduckgo-android", "okio"} \
        <= {p["project"] for p in picks}
    assert pool(dict(reversed(FULL.items())), reach=EVERY)().run()[0] == picks
    assert draw("8").run()[0] != picks


def test_the_projects_with_the_fewest_entries_go_first():
    draw = pool({**{(p, "docs-only"): 9 for p in EVERY[:6]}, ("p0", "resource"): 9})()
    draw.kept = [held("p0", n, "resource") for n in range(2)]
    for expected in (1, 2):
        for kind_left in range(5):
            draw.kept = [e for e in draw.kept if e["kind"] == "resource"]
            assert draw._take("docs-only")
            for pick in draw.picks:
                pick["kind"] = "drawn"
        counts = Counter(p["project"] for p in draw.picks)
        assert counts == {p: expected for p in EVERY[1:6]}, counts


def test_a_scarce_kind_is_drawn_before_a_plentiful_one_fills_its_repository():
    # p0 alone has resources: drawn after the plentiful kinds, it could be at its cap already.
    only = {(p, kind): 1 for p in EVERY[1:] for kind in hs.KINDS if kind != "resource"}
    only.update({("p0", kind): 9 for kind in hs.KINDS if kind != "kotlin-move"})
    named = dict.fromkeys(zip(NAMED, ("docs-only", "test-only", "build-script", "dependency-bump")), 1)
    draw = pool({**only, **named}, reach=EVERY)
    for seed in "abcdef":
        one = draw(seed)
        try:
            one.run()
        except hs.NoPick as error:
            assert not str(error).startswith("resource"), error
        assert sum(p["kind"] == "resource" for p in one.picks) == 3, one.picks


def test_the_position_in_a_kind_is_part_of_its_seed():
    one = pool({("p0", "docs-only"): 40})
    first, second = one(), one()
    second.kept = [held("q", 1, "docs-only")]
    second.known["q"] = hs.Project("q", False, set())
    assert first._take("docs-only") and second._take("docs-only")
    assert first.picks != second.picks


def test_a_required_group_without_a_candidate_stops_with_its_name():
    without = {key: n for key, n in FULL.items() if key[0] != "spring-security"}
    assert "spring-security" in refusal(pool(without, reach=EVERY)())
    kept = [held("spring-security", 1, "docs-only")]
    assert pool(without, reach=EVERY, kept=kept)().run()[0]


def test_a_quota_without_a_candidate_stops_and_is_not_relaxed():
    without = {key: n for key, n in FULL.items() if key[1] != "docs-only"}
    assert refusal(pool(without, reach=EVERY)()).startswith("docs-only: 3 entries wanted")


def test_a_repository_is_capped_over_all_its_project_files():
    same = {p: "one" for p in EVERY[:8]}
    draw = pool(FULL, reach=EVERY, repositories=same)()
    refusal(draw)
    assert sum(p["project"] in same for p in draw.picks) == hs.CAP
    kept = [held("p0", 1, "resource"), held("p1", 2, "resource"), held("p0", 3, "docs-only"),
            held("p1", 4, "docs-only"), held("p1", 5, "docs-only"), held("p0", 6, "test-only")]
    draw = pool({}, repositories=same, kept=kept)()
    assert len(draw.retired) == 2 and {cap for _, cap in draw.retired} == {hs.CAP}
    # The last entry of a kind stays, whatever the seed.
    assert all(pool({}, repositories=same, kept=kept)(str(seed)).kept.count(kept[5]) == 1
               for seed in range(30))


def test_the_seed_picks_what_is_retired_and_the_slowest_project_sets_the_cap():
    same = {"p0": "one", "p1": "one"}
    kept = [held("p0", 1, "resource"), held("p1", 2, "resource"), held("p0", 3, "resource"),
            held("p1", 4, "resource")]
    slow = {"p1": hs.SLOW_SECONDS + 1}
    gone = [tuple(sorted(e["commit"] for e, _ in pool({}, repositories=same, kept=kept, seconds=slow)(
        str(seed)).retired)) for seed in range(12)]
    assert {len(commits) for commits in gone} == {2} and len(set(gone)) > 1, gone


def test_an_entry_outside_the_draw_is_never_retired_nor_counted():
    outside = [held("p0", n, "resource", outside_draw=True) for n in range(9)]
    draw = pool({}, kept=outside)()
    assert draw.retired == [] and draw.kept == [] and draw._short("resource")


def test_retiring_stops_at_the_last_entry_of_each_kind():
    kept = [held("p0", n, kind) for n, kind in enumerate(hs.KINDS)]
    assert pool({}, kept=kept)().retired == []


def test_a_slow_project_holds_two_and_a_slower_one_gets_nothing_new():
    slow = {"p0": hs.SLOW_SECONDS + 1, "p1": hs.TOO_SLOW_SECONDS + 1}
    only = {key: n for key, n in FULL.items() if key[0] in ("p0", "p1", "p2", "p3", *NAMED)}
    draw = pool(only, reach=EVERY, seconds=slow)()
    refusal(draw)
    counts = Counter(p["project"] for p in draw.picks)
    assert counts["p0"] == hs.SLOW_CAP and "p1" not in counts and counts["p2"] == hs.CAP, counts
    kept = [held("p1", n, "resource") for n in range(3)]
    assert len(pool({}, seconds=slow, kept=kept)().retired) == 1


def test_maven_never_holds_more_than_half():
    maven = EVERY
    draw = pool(FULL, reach=EVERY, maven=maven)()
    refusal(draw)
    assert sum(p["project"] in maven for p in draw.picks) == sum(hs.WANTED.values()) // 2


def test_listed_red_and_second_file_commits_are_never_drawn():
    sha = hashlib.sha1(b"p0 docs-only 0").hexdigest()
    one = {("p0", "docs-only"): 1}
    assert pool(one)().pool == [("p0", sha)]
    for kept in ({"retired": "0.12: gone"}, {"outside_draw": True}, {}):
        assert pool(one, kept=[{"project": "p0", "commit": sha, "kind": "docs-only", **kept}])().pool == []
    assert pool(one, red=[sha])().pool == []
    assert pool({("mockito-junit4", "docs-only"): 1})().pool == []


def test_a_body_change_without_a_map_stops_naming_its_project_and_moves_no_earlier_pick():
    bodies = {**FULL, **{(p, "body"): 2 for p in EVERY}}
    mapped, asked, first = [], [], None
    while True:
        draw = pool(bodies, reach=mapped)()
        try:
            draw.run()
            break
        except hs.NoPick as error:
            assert "has no reach map" in str(error)
            asked.append(str(error).split()[1])
        assert first is None or draw.picks[:len(first)] == first
        first, mapped = draw.picks, mapped + [asked[-1]]
    assert draw.picks[:len(first)] == first and len(asked) == len(set(asked)) > 1
    # The maps recorded in any order, and more of them than asked for, give the same list.
    assert pool(bodies, reach=EVERY)().run()[0] == draw.picks


def test_the_pool_is_the_measured_pairs_of_every_run():
    # Two runs of everything a pair, whatever its selecting run and re-runs took.
    rows = [{"sha": "1" * 40, "outcome": "measured", "seconds": 900, "seconds_by_run": {"full": 5}},
            {"sha": "2" * 40, "outcome": "excluded", "reason": "budget"}]
    first = {"projects": {"p": {"rows": rows}}}
    second = {"projects": {"p": {"rows": [{**rows[0], "seconds_by_run": {"full": 15}},
                                          {"sha": "3" * 40, "outcome": "measured",
                                           "seconds_by_run": {"full": 25}}]}}}
    expected = ({"p": {"1" * 40, "3" * 40}}, {"p": 30})
    assert hs.measured_pairs([first, second]) == hs.measured_pairs([second, first]) == expected


def test_a_body_change_in_the_pool_says_whether_a_map_could_label_it():
    repo = fixture()
    try:
        got = {name: hs.kind_in_pool(repo.root, repo.shas[name], None)
               for name in ("leaf", "resource", "unknown")}
        assert got == {"leaf": hs.UNMAPPED, "resource": "resource", "unknown": None}, got
        share = {"com.example.Leaf": 0.1}.get
        assert hs.kind_in_pool(repo.root, repo.shas["leaf"], share) == "body"
        assert hs.kind_in_pool(repo.root, repo.shas["leaf"], REACH.get) == "leaf-body"
    finally:
        shutil.rmtree(os.path.dirname(repo.root), ignore_errors=True)


def test_the_list_keeps_every_entry_and_gains_the_draw():
    text = 'seed = "1"\n\n' + entry(project="p") + "\n" + entry(commit="b" * 40, project="p")
    picks = [{"project": "q", "commit": "c" * 40, "kind": "resource"}]
    _, listed = hs.load(write(text))
    out = hs.redraw(text, picks, [(listed[0], 4)], seed="7", pools=["9", "7"], release="0.14",
                    maps={"q": "d" * 40})
    header, entries = hs.load(write(out))
    assert header["seed"] == "1" and header["draw"] == [
        {"release": "0.14", "seed": "7", "pools": ["7", "9"], "maps": {"q": "d" * 40}}]
    assert entries[0].pop("retired") == "0.14: over the cap of 4 per project, chosen by the seed"
    assert entries[:2] == [{k: v for k, v in e.items() if k != "retired"} for e in listed]
    assert entries[2] == {**picks[0], "why": "drawn (seed 7)", "added": "0.14"}
    assert hs.redraw(out, [], [], seed="7", pools=["7"], release="0.14", maps={}) == out


def test_an_addition_keeps_its_reason_and_stands_outside_the_draw():
    kinds = {f"{9:040x}": "test-only"}
    added = hs.added_entries([["q", f"{9:040x}", 'forced "before"'], ["q", f"{8:040x}", "why"]],
                             lambda project, sha: kinds.get(sha), {f"{1:040x}"})
    text = hs.redraw(entry(project="p"), [], [], seed="5", pools=[], release="0.14", maps={},
                     added=added)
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


def test_a_project_file_says_its_repository_build_and_red_commits():
    directory = tempfile.mkdtemp(prefix="history-set-red-")
    try:
        with open(os.path.join(directory, "p.toml"), "w") as handle:
            handle.write('url = "https://github.com/A/b.git"\nbuild = "maven"\n\n[[history_red]]\n'
                         'commit = "' + "1" * 40 + '"\nwhy = "fails"\n')
        assert hs.projects_of(["p"], directory) == {"p": ("https://github.com/a/b", True, {"1" * 40})}
    finally:
        shutil.rmtree(directory, ignore_errors=True)


if __name__ == "__main__":
    for name, case in sorted(globals().items()):
        if name.startswith("test_"):
            case()
    print("ok")
