"""The history set: a fixed list of real commits, each labelled with the kind of change it is.

The history walk's `latest` window is a different, unlabelled sample each release, so two releases'
figures cannot be compared and say nothing about which kind of change selection handles well. The
set is a committed list, `bench/history-set.toml`, walked by `history.yml`'s `window=set`: each
entry alone, as a window of one commit, its first parent the base. Releases compare kind by kind
on the entries both ran.

An entry is never edited in place. One that stops being walked keeps its row with
`retired = "<release>: <reason>"`, and a new one names the release it was `added` in.

Picks are not chosen by hand. `classify` decides a commit's kind from its diff alone, before any
outcome is read, and `pick` brings a list up to the quotas below from the measured pairs of earlier
history runs. It reads what a pair costs, never how selection did on it:

1. Retired: the entries of a repository beyond its cap, `CAP`, or `SLOW_CAP` where the median pair
   of its project takes over `SLOW_SECONDS`. The seed picks which; the last entry of a kind stays.
2. Candidates: the pairs that have a kind, less the commits a project file lists under
   `history_red` (every run walks them apart, because they fail), those listed already, retired ones
   included, the projects of `SECOND_FILES`, and those whose median pair takes over `TOO_SLOW_SECONDS`.
3. One pick for each group of `REQUIRED` that has no entry, in the first kind that wants one.
4. Then kind by kind up to `WANTED`: the kinds a diff alone decides, fewest candidates first, then
   `leaf-body`, then `central-class`. A pick is a project, at random among those with the fewest
   entries, then one of its commits. A repository at its cap is skipped, and a Maven project once
   Maven holds half of the wanted total.

A quota the rule cannot meet stops `pick` with its name; nothing relaxes it.

A body change needs its project's test reach to be `leaf-body` or `central-class`. The order in
which body changes are tried does not depend on any map: `pick` stops at the first project without
one and names it, and a change that turns out to be of the other kind, or of neither, is passed
over. So recording that map changes no earlier pick.

A commit chosen for another reason, such as a past run's outcome on it, is added with `--add` and
its reason, marked `outside_draw = true` and given the classifier's kind, or `unclassified` when
the classifier gives none. A run reports those entries in a row of their own, never in a kind's
figures or the total, which stay a sample drawn without reading any outcome.

    python3 bench/history_set.py check bench/history-set.toml
    python3 bench/history_set.py pick RUN_ID=HISTORY_JSON [RUN_ID=HISTORY_JSON ...] \
        --keep bench/history-set.toml --checkouts DIR --reach DIR --seed RUN_ID --release 0.14

`--reach DIR` holds one `<project>.json` per project, read from one map recorded at the newest
commit of that project's pool: `{"commit", "test_classes", "reach": {"<main class>": <test classes
that executed it>}}`. It stands for every candidate of the project, a coverage fact rather than a
selection outcome; the list's header names each map's commit.
"""

import argparse
import json
import os
import random
import re
import statistics
import subprocess
import sys
import tomllib
from collections import Counter, defaultdict
from typing import NamedTuple

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import maven_build  # noqa: E402

KINDS = ("leaf-body", "central-class", "constant-or-interface", "kotlin-move", "resource",
         "build-script", "dependency-bump", "docs-only", "test-only")
# The kind of an entry added outside the draw that the classifier cannot label.
UNCLASSIFIED = "unclassified"
# A main class executed by more than this share of the project's test classes makes a body change
# central; every changed class under LEAF makes it leaf. A pair between them is no candidate.
CENTRAL, LEAF = 0.25, 0.05
# How many entries of each kind the counted set wants.
WANTED = {**{kind: 3 for kind in KINDS}, "leaf-body": 4, "central-class": 4,
          "constant-or-interface": 4, "kotlin-move": 1}
# Entries a repository may hold, and one whose project's median pair takes over SLOW_SECONDS; from a
# project over TOO_SLOW_SECONDS nothing new is drawn.
CAP, SLOW_CAP = 4, 2
SLOW_SECONDS, TOO_SLOW_SECONDS = 1000, 2500
# Kinds of project the set must hold, each by at least one of the named projects.
REQUIRED = {"spring-security": ("spring-security",), "spring-petclinic": ("spring-petclinic",),
            "an Android app": ("duckduckgo-android",),
            "a Kotlin project": ("detekt", "ktlint", "okio", "mockk", "kotest",
                                 "kotlinx-serialization")}
# Second project files of a repository whose first one is in the pool.
SECOND_FILES = ("mockito-junit4", "spring-test", "jsoup")
# The two kinds only a reach map tells apart, in the order they are drawn, after every other kind.
BODY_KINDS = ("leaf-body", "central-class")
# A body change of a project without a reach map.
UNMAPPED = "unmapped"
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

class NoPick(Exception):
    """The rule cannot go on: a quota no candidate meets, or a project whose map it needs."""


class Project(NamedTuple):
    """What the draw reads of a project file."""
    repository: str
    maven: bool
    red: set


def projects_of(names, projects_dir):
    """`{name: Project}` from the project files."""
    known = {}
    for name in sorted(names):
        with open(os.path.join(projects_dir, f"{name}.toml"), "rb") as handle:
            project = tomllib.load(handle)
        url = re.sub(r"(?:\.git)?/*$", "", project.get("url") or name).lower()
        known[name] = Project(url, maven_build.is_maven(project),
                              {red["commit"] for red in project.get("history_red") or []})
    return known


def measured_pairs(histories):
    """`({project: {commits}}, {project: median seconds of a pair})` over every history run given;
    an excluded pair is no candidate, as it would likely be excluded every release. A pair counts as
    two runs of everything: what its selecting run took says how selection did."""
    commits, seconds = defaultdict(set), defaultdict(list)
    for history in histories:
        for project, data in history["projects"].items():
            for row in data.get("rows") or []:
                if row.get("outcome") == "measured":
                    commits[project].add(row["sha"])
                    seconds[project].append(2 * row["seconds_by_run"]["full"])
    return dict(commits), {name: statistics.median(sorted(taken)) for name, taken in seconds.items()}


def kind_in_pool(checkout, sha, reach):
    """`classify`'s kind; for a body change `unmapped` without a reach map, and `body` where the map
    puts it in neither body kind, so that the order body changes are tried in needs no map."""
    kind = classify(checkout, sha, reach)
    if kind or not classify(checkout, sha, lambda cls: 1.0):
        return kind
    return UNMAPPED if reach is None else "body"


class Draw:
    """The rule of the module's docstring over one pool. `known` is `projects_of`, `commits` and
    `seconds` are `measured_pairs`, `kinds` is `{(project, commit): kind_in_pool}`."""

    def __init__(self, entries, *, known, commits, seconds, kinds, seed):
        self.known, self.seconds, self.kinds, self.seed = known, seconds, kinds, seed
        self.kept = [e for e in active(entries) if not e.get("outside_draw")]
        self.retired, self.picks = [], []
        self._retire()
        listed = {e["commit"] for e in entries}
        self.pool = sorted((project, sha) for project, shas in commits.items() for sha in shas
                           if project not in SECOND_FILES and sha not in listed
                           and sha not in known[project].red
                           and seconds[project] <= TOO_SLOW_SECONDS)

    def _cap(self, project):
        return SLOW_CAP if self.seconds.get(project, 0) > SLOW_SECONDS else CAP

    def _retire(self):
        by_repository = defaultdict(set)
        for entry in self.kept:
            by_repository[self.known[entry["project"]].repository].add(entry["project"])
        for names in sorted(sorted(group) for group in by_repository.values()):
            cap = min(map(self._cap, names))
            while True:
                held = [e for e in self.kept if e["project"] in names]
                of_kind = Counter(e["kind"] for e in self.kept)
                spare = sorted((e for e in held if of_kind[e["kind"]] > 1), key=lambda e: e["commit"])
                if len(held) <= cap or not spare:
                    break
                gone = random.Random(f"{self.seed}:retire:{names[0]}:{len(self.retired)}").choice(spare)
                self.kept.remove(gone)
                self.retired.append((gone, cap))

    def _held(self):
        return self.kept + self.picks

    def _short(self, kind):
        return sum(e["kind"] == kind for e in self._held()) < WANTED[kind]

    def _open(self, kind, only=None):
        """The pool's pairs that may still be drawn for `kind`; for a body kind every body change."""
        held = Counter(self.known[e["project"]].repository for e in self._held())
        maven = sum(self.known[e["project"]].maven for e in self._held())
        drawn = {e["commit"] for e in self.picks}
        kinds = (*BODY_KINDS, "body", UNMAPPED) if kind in BODY_KINDS else (kind,)
        return [(project, sha) for project, sha in self.pool
                if self.kinds.get((project, sha)) in kinds and sha not in drawn
                and (only is None or project in only)
                and held[self.known[project].repository] < self._cap(project)
                and not (self.known[project].maven and maven >= sum(WANTED.values()) // 2)]

    def _take(self, kind, only=None):
        """Draws one entry of `kind`; False when no candidate is left."""
        have = sum(e["kind"] == kind for e in self._held())
        rnd = random.Random(f"{self.seed}:{kind}:{have}")
        left = self._open(kind, only)
        held = Counter(self.known[e["project"]].repository for e in self._held())
        while left:
            fewest = min(held[self.known[project].repository] for project, _ in left)
            project = rnd.choice(sorted({p for p, _ in left if held[self.known[p].repository] == fewest}))
            sha = rnd.choice([s for p, s in left if p == project])
            found = self.kinds[project, sha]
            if found == UNMAPPED:
                raise NoPick(f"{kind}: {project} has no reach map; record one at its pool's newest "
                             f"commit and run pick again")
            if found == kind:
                self.picks.append({"project": project, "commit": sha, "kind": kind})
                return True
            left.remove((project, sha))
        return False

    def run(self):
        """`(picks, [(retired entry, its cap)])`, or `NoPick`."""
        bare = [kind for kind in KINDS if kind not in BODY_KINDS]
        order = sorted(bare, key=lambda k: (len(self._open(k)), KINDS.index(k))) + list(BODY_KINDS)
        for name, group in REQUIRED.items():
            if not any(e["project"] in group for e in self._held()) and not any(
                    self._short(kind) and self._take(kind, group) for kind in order):
                raise NoPick(f"no candidate for the required {name} ({', '.join(group)})")
        for kind in order:
            while self._short(kind):
                if not self._take(kind):
                    raise NoPick(f"{kind}: {WANTED[kind]} entries wanted, and no candidate is left")
        return self.picks, self.retired


def _table(values):
    return "{ " + ", ".join(f"{json.dumps(k)} = {json.dumps(v)}"
                            for k, v in sorted(values.items())) + " }"


def redraw(text, picks, retired, *, seed, pools, release, maps, added=()):
    """The list `text` with the draw's changes and nothing else: a `retired` line on each entry over
    its cap, the picks and additions at the end, and the draw's seed, pools and maps in the header.
    Unchanged when the draw changed nothing."""
    if not (picks or retired or added):
        return text
    over = {entry["commit"]: cap for entry, cap in retired}
    head, *blocks = text.split("[[entry]]\n")
    if picks or retired:
        head += (f'[[draw]]\nrelease = "{release}"\nseed = "{seed}"\n'
                 f"pools = {json.dumps(sorted(pools))}\nmaps = {_table(maps)}\n\n")
    out = [head]
    for block in blocks:
        for commit, cap in over.items():
            if f'commit = "{commit}"' in block:
                body = block.rstrip("\n")
                block = (f'{body}\nretired = "{release}: over the cap of {cap} per project, chosen by '
                         f'the seed"\n' + block[len(body) + 1:])
        out.append(block)
    text = "[[entry]]\n".join(out)
    new = [{**pick, "why": f"drawn (seed {seed})"} for pick in picks]
    new += [{**addition, "why": addition["reason"], "outside_draw": True} for addition in added]
    for entry in new:
        text += (f'\n[[entry]]\nproject = "{entry["project"]}"\ncommit = "{entry["commit"]}"\n'
                 f'kind = "{entry["kind"]}"\nwhy = {json.dumps(entry["why"])}\nadded = "{release}"\n'
                 + ("outside_draw = true\n" if entry.get("outside_draw") else ""))
    return text


def added_entries(additions, classify_pair, listed):
    """The entries for commits added outside the draw, each `(project, sha, reason)`, with the
    classifier's kind or `unclassified`. Raises ValueError on a malformed addition or a commit
    already in the list."""
    added, seen = [], set(listed)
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


def main(argv=None):
    parser = argparse.ArgumentParser(prog="history_set.py")
    sub = parser.add_subparsers(dest="command", required=True)
    check = sub.add_parser("check", help="validate a list")
    check.add_argument("path")
    pick = sub.add_parser("pick", help="print the list brought up to the quotas")
    pick.add_argument("histories", nargs="+", metavar="RUN_ID=HISTORY_JSON",
                      help="history runs whose measured pairs are the pool")
    pick.add_argument("--keep", required=True, help="the list to start from")
    pick.add_argument("--checkouts", required=True, help="one clone per project, named for it")
    pick.add_argument("--reach", required=True, help="one <project>.json reach file per project")
    pick.add_argument("--seed", required=True, help="a history run's id")
    pick.add_argument("--release", required=True)
    pick.add_argument("--add", nargs="*", default=[], metavar="PROJECT:SHA:REASON",
                      help="commits added outside the draw, each with its reason; reported "
                           "apart from the drawn entries")
    args = parser.parse_args(argv)
    if args.command == "check":
        header, entries = load(args.path)
        print(f"{len(entries)} entries, {len(active(entries))} active")
        return 0
    header, entries = load(args.keep)
    runs = dict(sorted(given.split("=", 1) for given in args.histories))
    histories = []
    for path in runs.values():
        with open(path, encoding="utf-8") as handle:
            histories.append(json.load(handle))
    commits, seconds = measured_pairs(histories)
    additions = [a.split(":", 2) for a in args.add]
    names = set(commits) | {e["project"] for e in entries} | {a[0] for a in additions}
    maps, reaches = {}, {}
    for name in sorted(names):
        path = os.path.join(args.reach, f"{name}.json")
        if os.path.isfile(path):
            with open(path, encoding="utf-8") as handle:
                data = json.load(handle)
            maps[name], reaches[name] = data["commit"], reach_of(data)
    known = projects_of(names, os.path.join(os.path.dirname(os.path.abspath(__file__)), "projects"))
    kinds = {(name, sha): kind_in_pool(os.path.join(args.checkouts, name), sha, reaches.get(name))
             for name, shas in commits.items() if name not in SECOND_FILES for sha in shas}
    try:
        picks, retired = Draw(entries, known=known, commits=commits, seconds=seconds, kinds=kinds,
                              seed=args.seed).run()
        added = added_entries(
            additions, lambda project, sha: classify(os.path.join(args.checkouts, project), sha,
                                                     reaches.get(project)),
            {e["commit"] for e in entries + picks})
    except (NoPick, ValueError) as error:
        raise SystemExit(str(error))
    with open(args.keep, encoding="utf-8") as handle:
        text = handle.read()
    earlier = header.get("maps") or {}
    sys.stdout.write(redraw(text, picks, retired, seed=args.seed, pools=runs, release=args.release,
                            maps={n: c for n, c in maps.items() if earlier.get(n) != c}, added=added))
    return 0


if __name__ == "__main__":
    sys.exit(main())
