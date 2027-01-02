"""Checks that a functional suite run as shards ran every test class exactly once.

A pull request runs each functional suite as several jobs, each the test classes the shard table
puts in its shard, or whose top-level name hashes to it when the table has no entry
(`-Pyoriwake.functional.shard=<index>/<count>`). A shard that filters too
much, one that never runs, or results that go missing would leave a class tested nowhere while every
job is green, so this check compares two things the shard filter does not produce:

- the candidates: the top-level classes in the functional test sources that declare a test, minus
  the break-attempt package, which runs as its own suite;
- what ran: the class of every testcase in each shard's JUnit XML.

It fails on a candidate that ran in no shard or in more than one, a class that ran but is no
candidate (a test shape the source scan does not know), and a shard whose results are missing.

    python .github/functional_shards.py candidates [--module maven]
    python .github/functional_shards.py check <shards-dir> --count N [--module maven]
    python .github/functional_shards.py ran <results-dir> --suite <module>/<os>/<task> --shard I/N
    python .github/functional_shards.py table <run-dir>... --suite <module>/<os>/<task> --count N

`<shards-dir>` holds one directory per shard, named `...-<index>-of-<count>`, each with that
shard's XML files. `ran` is one shard's check of itself, for the release's rehearsal, where no later
job reads the shards' results: `<results-dir>` holds its XML, and the classes in it are those this
script puts in shard `I`. Over `1..N` that is every candidate, each once.

`table` writes, into the shard table (.github/functional-shards.json), the
suite's classes assigned longest first to `N` shards by their mean test time over the runs given,
so the shards take about equal time. Each `<run-dir>` holds one run's downloaded shard artifacts,
at any count and of any suites (`gh run download <run> -p 'functional-*' -D <run-dir>`). A run of the
supported matrix is read too (`-p 'cell-*'`): each of its cells of the suite's operating system and
task is a measurement of its own, and the only one there is of a Windows suite.

The shard filters read the table; a class it lacks hashes, whatever its time, so test_ci.py fails
on a test class with no Linux entry (`unplaced`). An entry chosen by estimate is enough until the
table is next written from measured times. A Windows suite's entry may lack: it runs in the matrix
alone, whose shards have room for a class that hashed.
"""

import argparse
import glob
import json
import os
import re
import sys
import xml.etree.ElementTree as ElementTree
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
# Per module, its functional test sources and the break-attempt package that runs as its own suite.
MODULES = {
    "plugin": (os.path.join(ROOT, "plugin", "src", "functionalTest", "kotlin"),
               "io.github.zeuspizza.yoriwake.gradle.breaking"),
    "maven": (os.path.join(ROOT, "maven", "src", "functionalTest", "kotlin"),
              "io.github.zeuspizza.yoriwake.maven.breaking"),
}
SOURCES, SEPARATE_PACKAGE = MODULES["plugin"]
TABLE = os.path.join(HERE, "functional-shards.json")

TEST_ANNOTATION = re.compile(r"^\s*@(?:Test|ParameterizedTest|TestFactory|RepeatedTest|TestTemplate)\b", re.M)
PACKAGE = re.compile(r"^package\s+([\w.]+)", re.M)
# A class at the start of a line: a top-level one. Fixture sources inside string literals are
# indented, so they never match.
TOP_LEVEL_CLASS = re.compile(r"^((?:(?:internal|public|open|abstract|data|sealed)\s+)*)class\s+(\w+)", re.M)
SHARD_DIR = re.compile(r"-(\d+)-of-(\d+)$")
# A suite in the shard table: <module>/<os>/<task>.
SUITE = re.compile(r"(plugin|maven)/\w+/\w+")


def shard_of(name, count, placed=None):
    """The shard, 1..count, of a top-level class: its entry in `placed`, else the one its name hashes
    to, as the build files hash it."""
    return (placed or {}).get(name) or zlib.crc32(name.encode()) % count + 1


def candidates(sources=SOURCES, separate_package=SEPARATE_PACKAGE):
    """Every top-level, non-abstract class of a source file that declares a test."""
    found = set()
    for path in glob.glob(os.path.join(sources, "**", "*.kt"), recursive=True):
        with open(path, encoding="utf-8") as handle:
            text = handle.read()
        if not TEST_ANNOTATION.search(text):
            continue
        package = PACKAGE.search(text)
        package = package.group(1) if package else ""
        if package == separate_package or package.startswith(separate_package + "."):
            continue
        for modifiers, name in TOP_LEVEL_CLASS.findall(text):
            if "abstract" not in modifiers.split():
                found.add(f"{package}.{name}" if package else name)
    return found


def ran_in(shard_dir):
    """The top-level class of every testcase in a shard's XML, the shard's test time, and how many
    of its testcases were skipped (a class whose tests all skip still counts as run, as unsharded)."""
    classes, seconds, skipped = set(), 0.0, 0
    for path in glob.glob(os.path.join(shard_dir, "**", "*.xml"), recursive=True):
        root = ElementTree.parse(path).getroot()
        for case in root.iter("testcase"):
            classes.add((case.get("classname") or "").split("$", 1)[0])
            seconds += float(case.get("time") or 0)
            skipped += case.find("skipped") is not None
    classes.discard("")
    return classes, seconds, skipped


def check(shards_dir, count, sources=SOURCES, separate_package=SEPARATE_PACKAGE):
    """Problems with the shards under `shards_dir`, as lines; empty when they partition the suite."""
    problems = []
    shards = {}
    # No directory at all, as when no artifact matched, is every shard missing, said as such.
    for entry in sorted(os.listdir(shards_dir)) if os.path.isdir(shards_dir) else []:
        match = SHARD_DIR.search(entry)
        if not match or not os.path.isdir(os.path.join(shards_dir, entry)):
            continue
        index, of = int(match.group(1)), int(match.group(2))
        if of != count:
            problems.append(f"{entry} is a shard of {of}, not of {count}")
            continue
        shards[index] = ran_in(os.path.join(shards_dir, entry))
    for index in range(1, count + 1):
        if index not in shards:
            problems.append(f"shard {index} of {count} left no results")
    expected = candidates(sources, separate_package)
    if not expected:
        problems.append(f"no test class found under {sources}; the check would prove nothing")
    where = {}
    for index, (classes, seconds, skipped) in sorted(shards.items()):
        print(f"shard {index}/{count}: {len(classes)} classes, {seconds / 60:.1f} min of tests, {skipped} skipped")
        for name in classes:
            where.setdefault(name, []).append(index)
    for name in sorted(expected):
        if name not in where:
            problems.append(f"{name} ran in no shard")
        elif len(where[name]) > 1:
            problems.append(f"{name} ran in shards {where[name]}")
    for name in sorted(set(where) - expected):
        problems.append(f"{name} ran but is no test class the sources declare; the source scan missed it")
    return problems


def ran_problems(results_dir, suite, index, count, table, modules=None):
    """Why shard `index` of `count` of a suite did not run exactly its own classes, as lines."""
    placed = table.get(suite, {}).get(str(count))
    expected = {name for name in candidates(*(modules or MODULES)[suite.split("/", 1)[0]])
                if shard_of(name, count, placed) == index}
    ran, seconds, skipped = ran_in(results_dir)
    print(f"{suite} shard {index}/{count}: {len(ran)} classes, {seconds / 60:.1f} min of tests, {skipped} skipped")
    if not expected:
        return [f"no test class is in shard {index} of {count}; the check would prove nothing"]
    if not ran:
        return [f"no test results under {results_dir}"]
    return [f"{name} is in this shard and did not run" for name in sorted(expected - ran)] \
        + [f"{name} ran and is not in this shard" for name in sorted(ran - expected)]


def artifact_prefix(suite):
    """How the names of the artifacts holding a suite's shards start, before `<index>-of-<count>`."""
    module, os_name, task = suite.split("/")
    return f"functional-{'maven' if module == 'maven' else os_name}-{task}-"


def class_times(run_dir, suite):
    """Seconds of tests per top-level class, one answer per time the suite ran in the run: its shard
    artifacts under `run_dir`, and each matrix cell of its operating system and task."""
    measured = {}
    _, os_name, task = suite.split("/")
    prefix = artifact_prefix(suite)
    for entry in sorted(os.listdir(run_dir)):
        sharded = SHARD_DIR.search(entry)
        if entry.startswith(prefix) and sharded:
            ran, where = prefix, os.path.join(run_dir, entry)
        elif entry.startswith(f"cell-{os_name}-") and suite.startswith("plugin/"):
            # A cell's directory holds its one task's results under the task's name.
            ran, where = entry[:sharded.start()] if sharded else entry, os.path.join(run_dir, entry, task)
        else:
            continue
        times = measured.setdefault(ran, {})
        for path in glob.glob(os.path.join(where, "**", "*.xml"), recursive=True):
            for case in ElementTree.parse(path).getroot().iter("testcase"):
                name = (case.get("classname") or "").split("$", 1)[0]
                if name:
                    times[name] = times.get(name, 0.0) + float(case.get("time") or 0)
    return [times for times in measured.values() if times]


def mean_times(run_dirs, suite):
    """Each class's mean seconds over the times it ran: a run cut short lacks some."""
    measured = {}
    for run_dir in run_dirs:
        ran = class_times(run_dir, suite)
        if not ran:
            print(f"{run_dir} has no results of {suite}: left out of the mean", file=sys.stderr)
        for times in ran:
            for name, seconds in times.items():
                measured.setdefault(name, []).append(seconds)
    return {name: sum(seconds) / len(seconds) for name, seconds in measured.items()}


def assign(times, count):
    """Each class's shard, 1..count: longest first, each to the shard with the least time so far
    (the lowest index on a tie), so the same times always give the same table."""
    loads = [0.0] * count
    shards = {}
    for name, seconds in sorted(times.items(), key=lambda item: (-item[1], item[0])):
        index = loads.index(min(loads))
        loads[index] += seconds
        shards[name] = index + 1
    return shards


def table_problems(table):
    """What makes a shard table one the filters cannot use: each suite's counts map class names to
    a shard in 1..count."""
    problems = []
    if not isinstance(table, dict):
        return ["the table is no JSON object"]
    for suite, counts in table.items():
        if not SUITE.fullmatch(suite) or not isinstance(counts, dict):
            problems.append(f"{suite}: not a <module>/<os>/<task> suite with its counts")
            continue
        for count, shards in counts.items():
            if not count.isdigit() or int(count) < 1 or not isinstance(shards, dict) or not shards:
                problems.append(f"{suite}: {count} is no shard count with classes")
                continue
            for name, index in shards.items():
                if not isinstance(index, int) or not 1 <= index <= int(count):
                    problems.append(f"{suite}: {name} is in shard {index}, not one of 1..{count}")
    return problems


def unplaced(table, modules=None):
    """Each functional test class a Linux suite's shards in `table` have no entry for, as a line naming
    the entry to add. The shard it names is the one the class hashes to, as the build files hash it.
    A Windows suite may lack one (see above), so a new test class needs no measurement there."""
    problems = []
    found = {module: candidates(*where) for module, where in (modules or MODULES).items()}
    for suite, counts in sorted(table.items()):
        if suite.split("/")[1] != "linux":
            continue
        for count, shards in sorted(counts.items()):
            for name in sorted(found[suite.split("/", 1)[0]] - set(shards)):
                index = shard_of(name, int(count))
                problems.append(f'{name} has no shard: add "{name}": {index} to "{suite}", "{count}" in'
                                " .github/functional-shards.json. Any shard passes; for a class of several"
                                " minutes take the one with the least minutes in the last run's check job.")
    return problems


def write_table(run_dirs, suite, count, path=TABLE, sources=None):
    """Replaces the suite's entry for `count` in the table at `path` with the assignment of the mean
    times over `run_dirs`, of the classes in `sources` only when given (an earlier run may have one
    since removed); returns the minutes of tests per shard. A class in `sources` that no run has
    keeps the shard it had, which may be somebody's estimate."""
    times = mean_times(run_dirs, suite)
    if sources is not None:
        times = {name: seconds for name, seconds in times.items() if name in sources}
    if not times:
        raise SystemExit(f"no test results of {suite} under {', '.join(run_dirs)}")
    table = {}
    if os.path.exists(path):
        with open(path, encoding="utf-8") as handle:
            table = json.load(handle)
    shards = assign(times, count)
    kept = {name: index for name, index in table.get(suite, {}).get(str(count), {}).items()
            if name in (sources or ()) and name not in times}
    for name, index in sorted(kept.items()):
        print(f"not measured: {name} keeps shard {index}", file=sys.stderr)
    table.setdefault(suite, {})[str(count)] = dict(sorted({**shards, **kept}.items()))
    problems = table_problems(table)
    if problems:
        raise SystemExit("\n".join(problems))
    with open(path, "w", encoding="utf-8") as handle:
        json.dump(table, handle, indent=1, sort_keys=True)
        handle.write("\n")
    return {index: sum(times[n] for n, i in shards.items() if i == index) / 60 for index in range(1, count + 1)}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)
    listing = sub.add_parser("candidates", help="print the test classes the sources declare")
    listing.add_argument("--module", choices=sorted(MODULES), default="plugin")
    run = sub.add_parser("check", help="check that the shards ran every test class exactly once")
    run.add_argument("shards_dir")
    run.add_argument("--count", type=int, required=True)
    run.add_argument("--module", choices=sorted(MODULES), default="plugin")
    own = sub.add_parser("ran", help="check that one shard ran exactly its own test classes")
    own.add_argument("results_dir")
    own.add_argument("--suite", required=True, help="<module>/<os>/<task>, as plugin/linux/functionalTest")
    own.add_argument("--shard", required=True, help="<index>/<count>, as the build's own property")
    table = sub.add_parser("table", help="write a suite's shards for a count into the shard table")
    table.add_argument("run_dirs", nargs="+", metavar="run_dir")
    table.add_argument("--suite", required=True, help="<module>/<os>/<task>, as plugin/linux/functionalTest")
    table.add_argument("--count", type=int, required=True)
    args = parser.parse_args(argv)
    if args.command == "candidates":
        for name in sorted(candidates(*MODULES[args.module])):
            print(name)
        return 0
    if args.command != "check" and not SUITE.fullmatch(args.suite):
        parser.error(f"{args.suite} is no <module>/<os>/<task> suite")
    if args.command == "ran":
        shard = re.fullmatch(r"([1-9]\d*)/([1-9]\d*)", args.shard)
        if not shard or int(shard.group(1)) > int(shard.group(2)):
            parser.error(f"{args.shard} is no <index>/<count>, with 1 <= index <= count")
        with open(TABLE, encoding="utf-8") as handle:
            table = json.load(handle)
        problems = table_problems(table) or ran_problems(
            args.results_dir, args.suite, int(shard.group(1)), int(shard.group(2)), table)
        for problem in problems:
            print(f"FAIL: {problem}", file=sys.stderr)
        if not problems:
            print("OK: this shard ran exactly its own test classes")
        return 1 if problems else 0
    if args.command == "table":
        sources = candidates(*MODULES[args.suite.split("/", 1)[0]])
        for index, minutes in write_table(args.run_dirs, args.suite, args.count, TABLE, sources).items():
            print(f"shard {index}/{args.count}: {minutes:.1f} min of tests")
        with open(TABLE, encoding="utf-8") as handle:
            missing = unplaced({args.suite: {str(args.count): json.load(handle)[args.suite][str(args.count)]}})
        for problem in missing:
            print(f"not measured: {problem}", file=sys.stderr)
        return 1 if missing else 0
    problems = check(args.shards_dir, args.count, *MODULES[args.module])
    for problem in problems:
        print(f"FAIL: {problem}", file=sys.stderr)
    if not problems:
        print(f"OK: every test class ran in exactly one of {args.count} shards")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
