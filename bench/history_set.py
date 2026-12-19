"""The history set: a fixed list of real commits, each labelled with the kind of change it is.

The history walk's `latest` window is a different, unlabelled sample each release, so two releases'
figures cannot be compared and say nothing about which kind of change selection handles well. The
set is a committed list, `bench/history-set.toml`, walked by `history.yml`'s `window=set`: each
entry alone, as a window of one commit, its first parent the base. Releases compare kind by kind
on the entries both ran.

An entry is never edited in place. One that stops being walked keeps its row with
`retired = "<release>: <reason>"`, and a new one names the release it was `added` in.

Picks are not chosen by hand. `classify` decides a commit's kind from its diff alone, before any
outcome is read, and `pick` draws from a history run's measured pairs: within each kind, every
candidate with a failure at risk first (only those can show a miss), up to three, then a draw
seeded with the run's id, so the list reproduces from the pool, the rule and the seed.

A commit chosen for another reason, such as a past run's outcome on it, is added with `--add` and
its reason, marked `outside_draw = true` and given the classifier's kind, or `unclassified` when
the classifier gives none. A run reports those entries in a row of their own, never in a kind's
figures or the total, which stay a sample drawn without reading any outcome.

    python3 bench/history_set.py check bench/history-set.toml
    python3 bench/history_set.py pick HISTORY_JSON --checkouts DIR --reach DIR --seed RUN_ID \
        --release 0.11 [--fill moshi resilience4j grpc-java]

`--reach DIR` holds one `<project>.json` per project, read from one map recorded at the newest
commit of that project's pool: `{"commit", "test_classes", "reach": {"<main class>": <test classes
that executed it>}}`. It stands for every candidate of the project, a coverage fact rather than a
selection outcome; the draft's header names each map's commit.
"""

import argparse
import json
import os
import random
import re
import subprocess
import sys
import tomllib

KINDS = ("leaf-body", "central-class", "constant-or-interface", "kotlin-move", "resource",
         "build-script", "dependency-bump", "docs-only", "test-only")
# The kind of an entry added outside the draw that the classifier cannot label.
UNCLASSIFIED = "unclassified"
# A main class executed by more than this share of the project's test classes makes a body change
# central; every changed class under LEAF makes it leaf. A pair between them is no candidate.
CENTRAL, LEAF = 0.25, 0.05
# Picks per kind: the at-risk pairs first, up to AT_RISK, then the draw up to PER_KIND.
PER_KIND, AT_RISK = 2, 3
# The fill walks this many first-parent commits back from the checkout's tip.
FILL_COMMITS = 200
SHA = re.compile(r"^[0-9a-f]{40}$")
SOURCE = re.compile(r"(?:^|/)src/main/(?:java|kotlin|groovy|scala)/(.+)\.(?:java|kt|groovy|scala)$")
RESOURCE = re.compile(r"(?:^|/)src/main/resources/")
# Test sources: a source set whose name holds "test" (test, testFixtures, integrationTest, ...).
TEST = re.compile(r"(?:^|/)src/[A-Za-z]*[Tt]est[A-Za-z]*/")
BUILD_NAMES = ("pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle",
               "settings.gradle.kts", "gradle.properties")
VERSION = re.compile(r"\d+(?:\.\d+)+(?:[-.][A-Za-z0-9]+)*")
# A constant: a static final field of a primitive or String type (not a logger or other object
# built at class load), or a Kotlin `const val`.
CONSTANT = re.compile(r"\bstatic\s+final\s+(?:byte|short|int|long|float|double|char|boolean|String)"
                      r"\s+\w+\s*=|\bconst\s+val\b")
INTERFACE = re.compile(r"^(?:public\s+|internal\s+|sealed\s+|fun\s+)*(?:@)?interface\s+\w+",
                       re.MULTILINE)
PACKAGE = re.compile(r"^\s*package\s+([\w.]+)", re.MULTILINE)


# ---- the list -----------------------------------------------------------------------------------

def load(path):
    """The list's header and entries, refused with every fault named: an unknown kind, a missing
    field or reason, a commit that is not a full sha, the same commit twice."""
    with open(path, "rb") as handle:
        data = tomllib.load(handle)
    entries = data.get("entry") or []
    faults, seen = [], set()
    for number, entry in enumerate(entries, 1):
        where = f"entry {number} ({entry.get('project')} {str(entry.get('commit'))[:12]})"
        for field in ("project", "commit", "kind", "why", "added"):
            if not str(entry.get(field) or "").strip():
                faults.append(f"{where}: no {field}")
        if "outside_draw" in entry and entry["outside_draw"] is not True:
            faults.append(f"{where}: outside_draw is not true")
        allowed = (*KINDS, UNCLASSIFIED) if entry.get("outside_draw") else KINDS
        if entry.get("kind") and entry["kind"] not in allowed:
            faults.append(f"{where}: kind {entry['kind']!r} is not one of {', '.join(allowed)}")
        if entry.get("commit") and not SHA.match(entry["commit"]):
            faults.append(f"{where}: commit is not a full sha")
        if (entry.get("project"), entry.get("commit")) in seen:
            faults.append(f"{where}: listed twice")
        seen.add((entry.get("project"), entry.get("commit")))
        if "retired" in entry and not str(entry["retired"]).strip():
            faults.append(f"{where}: retired without a release and reason")
    if faults:
        raise ValueError(f"{path}: " + "; ".join(faults))
    return {key: value for key, value in data.items() if key != "entry"}, entries


def active(entries):
    """The entries a run walks: every one not retired."""
    return [entry for entry in entries if "retired" not in entry]


# ---- the kind of a commit -----------------------------------------------------------------------

def _git(checkout, *args):
    return subprocess.run(["git", "-C", checkout, *args], capture_output=True, text=True,
                          check=True).stdout


def _show(checkout, sha, path):
    out = subprocess.run(["git", "-C", checkout, "show", f"{sha}:{path}"], capture_output=True,
                         text=True)
    return out.stdout if out.returncode == 0 else ""


def is_build(path):
    name = path.rsplit("/", 1)[-1]
    return (name in BUILD_NAMES or name.endswith(".versions.toml")
            or path.startswith(("buildSrc/", "build-logic/", "gradle/")) and not name.endswith(".jar"))


def is_docs(path):
    return path.lower().endswith((".md", ".markdown")) or path.startswith("docs/") \
        or "/docs/" in path


def changes(checkout, sha):
    """`[(status, old, new)]` of the commit against its first parent, renames found."""
    out = _git(checkout, "diff", "--name-status", "-M", f"{sha}^1", sha)
    result = []
    for line in out.splitlines():
        parts = line.split("\t")
        status = parts[0][0]
        result.append((status, parts[1], parts[-1]))
    return result


def changed_lines(checkout, sha, paths):
    """The removed and added lines of `paths`, without context; a moved file's unchanged lines
    are not counted."""
    out = _git(checkout, "diff", "--unified=0", "-M", f"{sha}^1", sha, "--", *paths)
    removed, added = [], []
    for line in out.splitlines():
        if line.startswith(("---", "+++")):
            continue
        if line.startswith("-"):
            removed.append(line[1:])
        elif line.startswith("+"):
            added.append(line[1:])
    return removed, added


def main_class(path):
    """The class a main source file declares, by its path, or None for any other file."""
    match = SOURCE.search(path)
    return match.group(1).replace("/", ".") if match else None


def classify(checkout, sha, reach=None):
    """The commit's kind, or None when it matches no rule or more than one.

    Only test sources: `test-only`. Only Markdown or docs: `docs-only`. Only build files, every
    changed line differing from a removed one in version literals alone: `dependency-bump`; other
    build-file edits: `build-script`. Only main resources: `resource`. Main sources, test and docs
    files beside them aside: a renamed Kotlin file whose package changed is `kotlin-move`, a changed
    constant or a changed interface `constant-or-interface` (both at once: no candidate); else a
    body change, `central-class` when a changed class is executed by more than a quarter of the
    project's test classes, `leaf-body` when every changed class is executed by some test class
    and by fewer than 5% (`reach(cls)` gives that share, None when the map does not know it).
    """
    entries = changes(checkout, sha)
    paths = [new for _, _, new in entries] + [old for status, old, new in entries if old != new]
    if not paths:
        return None
    tests = [p for p in paths if TEST.search(p)]
    docs = [p for p in paths if is_docs(p) and p not in tests]
    builds = [p for p in paths if is_build(p) and p not in tests]
    resources = [p for p in paths if RESOURCE.search(p)]
    sources = [p for p in paths if main_class(p) and not TEST.search(p)]
    other = set(paths) - set(tests) - set(docs) - set(builds) - set(resources) - set(sources)
    if len(tests) == len(paths):
        return "test-only"
    if len(docs) == len(paths):
        return "docs-only"
    if other:
        return None
    if builds:
        if set(builds) != set(paths):
            return None
        removed, added = changed_lines(checkout, sha, builds)
        bare = sorted(VERSION.sub("V", line) for line in removed)
        bumped = removed and bare == sorted(VERSION.sub("V", line) for line in added) \
            and sorted(removed) != sorted(added)
        return "dependency-bump" if bumped else "build-script"
    if resources:
        return "resource" if not sources and set(resources) | set(tests) | set(docs) == set(paths) \
            else None
    if not sources:
        return None
    rules = set()
    for status, old, new in entries:
        if status == "R" and new.endswith(".kt") and main_class(new):
            before = PACKAGE.search(_show(checkout, f"{sha}^1", old))
            after = PACKAGE.search(_show(checkout, sha, new))
            if (before and before.group(1)) != (after and after.group(1)):
                rules.add("kotlin-move")
    changed = [p for p in sources if p in {new for _, _, new in entries}]
    removed, added = changed_lines(checkout, sha, sources)
    if any(CONSTANT.search(line) for line in removed + added) \
            or any(INTERFACE.search(line) for line in removed + added) \
            or any(INTERFACE.search(_show(checkout, sha, p)) for p in changed):
        rules.add("constant-or-interface")
    if len(rules) > 1:
        return None
    if rules:
        return rules.pop()
    if reach is None:
        return None
    shares = [reach(main_class(p)) for p in sources]
    if any(share is None for share in shares):
        return None
    if any(share > CENTRAL for share in shares):
        return "central-class"
    if all(0 < share < LEAF for share in shares):
        return "leaf-body"
    return None


def reach_of(data):
    """`reach(cls)`: the share of the project's test classes that executed `cls`, from one map's
    reach file; a class the map never saw executed is 0."""
    total = data["test_classes"]
    counts = data["reach"]
    return lambda cls: counts.get(cls, 0) / total if total else None


# ---- picks --------------------------------------------------------------------------------------

def draw(candidates, seed):
    """Per kind, the picks: every at-risk candidate first, up to AT_RISK, then a draw seeded by
    `seed` and the kind up to PER_KIND. Candidates are `{"project", "commit", "kind", "at_risk"}`;
    the order in which they come does not change the picks."""
    picks = {}
    for kind in KINDS:
        pool = sorted((c for c in candidates if c["kind"] == kind),
                      key=lambda c: (c["project"], c["commit"]))
        risky = [c for c in pool if c["at_risk"]]
        if len(risky) > AT_RISK:
            risky = sorted(random.Random(f"{seed}:{kind}:at-risk").sample(risky, AT_RISK),
                           key=lambda c: (c["project"], c["commit"]))
        rest = [c for c in pool if c not in risky]
        wanted = max(0, PER_KIND - len(risky))
        drawn = random.Random(f"{seed}:{kind}").sample(rest, min(wanted, len(rest)))
        picks[kind] = risky + sorted(drawn, key=lambda c: (c["project"], c["commit"]))
    return picks


def pool_candidates(history, classify_pair, red=frozenset()):
    """The measured pairs of a history run's windows, each with its kind; excluded pairs are no
    candidates (they would likely be excluded every release), nor are the `red` commits, which
    every run already walks apart because they fail."""
    candidates = []
    for project, data in history["projects"].items():
        for row in data.get("rows") or []:
            if row.get("outcome") != "measured" or row["sha"] in red:
                continue
            kind = classify_pair(project, row["sha"])
            if kind:
                # A failure the walk already found flaky cannot show a miss.
                at_risk = set(row.get("at_risk") or []) - set(row.get("flaky") or [])
                candidates.append({"project": project, "commit": row["sha"], "kind": kind,
                                   "at_risk": len(at_risk)})
    return candidates


def red_commits(names, projects_dir):
    """The commits the named projects' files list under `history_red`."""
    red = set()
    for name in names:
        path = os.path.join(projects_dir, f"{name}.toml")
        if os.path.isfile(path):
            with open(path, "rb") as handle:
                red |= {r["commit"] for r in tomllib.load(handle).get("history_red") or []}
    return red


def mark_reruns(candidates, recurs=(), did_not_recur=()):
    """Applies the re-runs of at-risk pairs' failing tests alone at the commit: one that recurred
    stays at risk and says so; one that passed alone is drawn, not taken first. A sha that is no
    at-risk candidate is refused, so a typo cannot pass for a re-run."""
    at_risk = {c["commit"] for c in candidates if c["at_risk"]}
    unknown = sorted((set(recurs) | set(did_not_recur)) - at_risk)
    if unknown:
        raise ValueError(f"not an at-risk candidate: {', '.join(unknown)}")
    for candidate in candidates:
        if candidate["commit"] in did_not_recur:
            candidate.update(at_risk=0, did_not_recur=True)
        elif candidate["commit"] in recurs:
            candidate["recurs"] = True
    return candidates


def draft(picks, *, seed, source, release, maps, fill=None, fill_tips=None, recurs=(),
          did_not_recur=(), added=()):
    """The draft list as TOML: the rule's seed and pool, each map's commit, every kind with no
    pick named, then one entry per pick saying why it was taken."""
    missing = [kind for kind in KINDS if not picks.get(kind)]
    lines = ["# The history set: real commits walked one by one by history.yml's window=set,",
             "# picked by bench/history_set.py pick from the pool below; see that file's docstring.",
             f'seed = "{seed}"', f'pool = "{source}"',
             "# Test reach per project: one map each, at this commit, standing for every candidate.",
             "maps = { " + ", ".join(f'{json.dumps(p)} = {json.dumps(c)}' for p, c in sorted(maps.items())) + " }",
             f"missing = {json.dumps(missing)}",
             "# Commits a project file lists under `history_red` are no candidates: every run "
             "walks them apart.",
             "# At-risk pairs re-run alone at the commit, three times at most: failing again, or "
             "passing and so drawn.",
             f"recurs = {json.dumps(sorted(recurs))}",
             f"did_not_recur = {json.dumps(sorted(did_not_recur))}"]
    if fill:
        lines.append("# Kinds the pool lacked, filled from these projects' recent first-parent "
                     "history up to these tips: those pairs have no outcome in the pool.")
        lines.append("fill = [" + ", ".join(f'"{p}"' for p in fill) + "]")
        lines.append("fill_tips = { " + ", ".join(f"{json.dumps(p)} = {json.dumps(t)}"
                                                  for p, t in (fill_tips or {}).items()) + " }")
    for kind in KINDS:
        for pick in picks.get(kind) or []:
            if pick["at_risk"]:
                why = (f"at risk: {pick['at_risk']} failing test(s) in the pool's run, "
                       + ("failing again alone" if pick.get("recurs") else "not yet re-run alone"))
            elif pick.get("did_not_recur"):
                why = (f"drawn (seed {seed}); its failure at risk in the pool's run passed "
                       f"alone, so it is not taken first")
            elif pick.get("fill"):
                why = f"drawn from the fill (seed {seed}); no outcome in the pool"
            else:
                why = f"drawn (seed {seed})"
            lines += ["", "[[entry]]", f'project = "{pick["project"]}"',
                      f'commit = "{pick["commit"]}"', f'kind = "{kind}"', f'why = "{why}"',
                      f'added = "{release}"']
    for addition in added:
        lines += ["", "[[entry]]", f'project = "{addition["project"]}"',
                  f'commit = "{addition["commit"]}"', f'kind = "{addition["kind"]}"',
                  f'why = {json.dumps(addition["reason"])}', f'added = "{release}"',
                  "outside_draw = true"]
    return "\n".join(lines) + "\n"


def added_entries(additions, classify_pair, drawn):
    """The entries for commits added outside the draw, each `(project, sha, reason)`, with the
    classifier's kind or `unclassified`. Raises ValueError on a malformed addition or a commit
    already drawn or added."""
    added, seen = [], set(drawn)
    for addition in additions:
        if len(addition) != 3 or not SHA.match(addition[1]) or not addition[2].strip():
            raise ValueError(f"--add {':'.join(addition)}: not PROJECT:SHA:REASON with a full sha")
        project, sha, reason = addition
        if sha in seen:
            raise ValueError(f"--add {project}:{sha[:12]}: already in the list")
        seen.add(sha)
        added.append({"project": project, "commit": sha, "reason": reason,
                      "kind": classify_pair(project, sha) or UNCLASSIFIED})
    return added


def recent(checkout, tip="HEAD", commits=FILL_COMMITS):
    """The last `commits` first-parent commits up to `tip`, each with a parent."""
    shas = _git(checkout, "rev-list", "--first-parent", "-n", str(commits), tip).split()
    return [sha for sha in shas if _git(checkout, "rev-list", "--parents", "-n", "1", sha)
            .split()[1:]]


def main(argv=None):
    parser = argparse.ArgumentParser(prog="history_set.py")
    sub = parser.add_subparsers(dest="command", required=True)
    check = sub.add_parser("check", help="validate a list")
    check.add_argument("path")
    pick = sub.add_parser("pick", help="print a draft list from a history run's pool")
    pick.add_argument("history", help="the history run's history.json")
    pick.add_argument("--checkouts", required=True, help="one clone per project, named for it")
    pick.add_argument("--reach", required=True, help="one <project>.json reach file per project")
    pick.add_argument("--seed", required=True, help="the history run's id")
    pick.add_argument("--release", required=True)
    pick.add_argument("--pool-name", help="how the list names the pool (default: its path)")
    pick.add_argument("--recurs", nargs="*", default=[], metavar="SHA",
                      help="at-risk pairs whose failing tests failed again when re-run alone")
    pick.add_argument("--did-not-recur", nargs="*", default=[], metavar="SHA",
                      help="at-risk pairs whose failing tests passed when re-run alone: drawn, "
                           "not taken first")
    pick.add_argument("--fill", nargs="*", default=[],
                      help="projects whose recent history fills the kinds the pool lacks")
    pick.add_argument("--add", nargs="*", default=[], metavar="PROJECT:SHA:REASON",
                      help="commits added outside the draw, each with its reason; reported "
                           "apart from the drawn entries")
    pick.add_argument("--fill-tips", nargs="*", default=[], metavar="PROJECT=SHA",
                      help="the commit each fill project's history is read up to (default HEAD)")
    args = parser.parse_args(argv)
    if args.command == "check":
        header, entries = load(args.path)
        print(f"{len(entries)} entries, {len(active(entries))} active")
        return 0
    with open(args.history, encoding="utf-8") as handle:
        history = json.load(handle)
    maps, reaches = {}, {}
    additions = [a.split(":", 2) for a in args.add]
    for name in sorted(set(history["projects"]) | set(args.fill) | {a[0] for a in additions}):
        path = os.path.join(args.reach, f"{name}.json")
        if os.path.isfile(path):
            with open(path, encoding="utf-8") as handle:
                data = json.load(handle)
            maps[name], reaches[name] = data["commit"], reach_of(data)

    def classify_pair(project, sha):
        return classify(os.path.join(args.checkouts, project), sha, reaches.get(project))

    red = red_commits(set(history["projects"]) | set(args.fill),
                      os.path.join(os.path.dirname(os.path.abspath(__file__)), "projects"))
    candidates = mark_reruns(pool_candidates(history, classify_pair, red), args.recurs,
                             args.did_not_recur)
    picks = draw(candidates, args.seed)
    lacking = {kind for kind in KINDS if not picks[kind]}
    tips = dict(tip.split("=", 1) for tip in args.fill_tips)
    if lacking and args.fill:
        extra = []
        for project in args.fill:
            checkout = os.path.join(args.checkouts, project)
            tips[project] = _git(checkout, "rev-parse", tips.get(project, "HEAD")).strip()
            for sha in recent(checkout, tips[project]):
                kind = None if sha in red else classify_pair(project, sha)
                if kind in lacking:
                    extra.append({"project": project, "commit": sha, "kind": kind, "at_risk": 0,
                                  "fill": True})
        for kind, chosen in draw(extra, args.seed).items():
            if kind in lacking:
                picks[kind] = chosen
    try:
        added = added_entries(additions, classify_pair,
                              {pick["commit"] for chosen in picks.values() for pick in chosen})
    except ValueError as error:
        raise SystemExit(str(error))
    sys.stdout.write(draft(picks, seed=args.seed, source=args.pool_name or args.history,
                           release=args.release, maps=maps, fill=args.fill if lacking else None,
                           fill_tips=tips, recurs=args.recurs, did_not_recur=args.did_not_recur,
                           added=added))
    return 0


if __name__ == "__main__":
    sys.exit(main())
