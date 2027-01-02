#!/usr/bin/env python3
"""Whether a build with yoriwake does what the same build does without it.

Each project under `fixtures/same-build/` is copied without the plugin line and once more for each
way yoriwake runs, every copy with a user home of its own. All of them go through the same steps: a
clean build, the same again, a class of the tested module broken and put back, a class of a sibling
broken and put back. After each step the two are compared: how the build ended, what every task or
goal did, why it failed, which tests ran and failed, the reports, the build's own output, what git
sees, and whether the configuration cache entry was stored or reused.

What may differ is `fixtures/same-build/differs.toml`: exact names, each with the sentence of
`docs/reference.md` that says so. Any other difference fails the check, and so does an entry that no
job of a full run used.

    # what a pull request runs, on the plugins this checkout published
    python3 scripts/same_build.py --tier pull-request --version 0.0.0-check \\
        --repo plugin/build/local-repository --repo maven/build/local-repository
    # one project, on a version the Plugin Portal has
    python3 scripts/same_build.py jar-rewriting --version 0.11.0 --tool-version 9.8.0 --modes recording
    # the last job of a full run: every other job's result.json, below one directory
    python3 scripts/same_build.py --judge results
"""

import argparse
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import tomllib
import urllib.request
import xml.etree.ElementTree as ElementTree
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PROJECTS = os.path.join(ROOT, "fixtures", "same-build")
DIFFERS = os.path.join(PROJECTS, "differs.toml")
# The reference, and the page it hands its tables of properties and tasks to.
REFERENCES = tuple(os.path.join(ROOT, "docs", name) for name in ("reference.md", "commands.md"))

# A project's file holds this where the copies with yoriwake get the plugin, and its settings where
# they get the repository. The unmodified copy keeps the comment, so its lines number the same.
PLUGIN_MARK = "yoriwake goes here"
REPOSITORY_MARK = "yoriwake's repository goes here"

STEPS = ("S1", "S2", "S3", "S4")
# Each step's builds, in order: S3 and S4 break a class, then put it back.
BUILDS = {"S1": ("S1",), "S2": ("S2",), "S3": ("S3 broken", "S3 restored"), "S4": ("S4 broken", "S4 restored")}
ALL_BUILDS = tuple(build for step in STEPS for build in BUILDS[step])
# What a root `build/` is told as when it holds that alone.
CACHE_REPORT = "the configuration cache report"
BREAKS = {"S3": "module", "S4": "sibling"}
MODES = ("disabled", "recording", "observing", "selecting")
FLAGS = {
    "gradle": {"disabled": ["-Pyoriwake.disabled"], "recording": [], "observing": ["-Pyoriwake.observe"],
               "selecting": ["-Pyoriwake.select"]},
    "maven": {"disabled": ["-Dyoriwake.enabled=false"], "recording": [], "observing": ["-Dyoriwake.observe"],
              "selecting": ["-Dyoriwake.select"]},
}
# These read a map, so their first step follows a recording and a delete of what the build made.
NEEDS_MAP = ("observing", "selecting")
KINDS = ("exit", "failure", "task", "test", "report", "output", "console", "git", "configuration-cache", "left-behind")

# Each distribution a project may name, with the checksum its publisher gives.
DISTRIBUTIONS = {
    ("gradle", "8.14"): "61ad310d3c7d3e5da131b76bbf22b5a4c0786e9d892dae8c1658d4b484de3caa",
    ("gradle", "9.8.0"): "bafd5ce9cfaea0fbccfdc8439a1ac42fbd4cd9c89dc9a988228d8a2639a58e6c",
    ("maven", "3.9.16"): "831a8591fe20c8243b1dbe7d71e3244f31d1665b0804b2e825e38cbbe5ce0cafb8338851f90780735568773e0a6cd07bbec107cda0b896b008b861075358b6f6",
}
BUILD_TIMEOUT = 900


class CheckError(Exception):
    """The check could not be made: the fixture, the list or the machine is wrong, not yoriwake."""


# --- the projects ---------------------------------------------------------------------------------

def load_projects(root=PROJECTS):
    """Every project on disk by name, from its `project.toml`."""
    projects = {}
    for name in sorted(os.listdir(root)):
        path = os.path.join(root, name, "project.toml")
        if not os.path.isfile(path):
            continue
        with open(path, "rb") as handle:
            project = tomllib.load(handle)
        project["name"], project["directory"] = name, os.path.join(root, name)
        for key in ("reason", "tool", "versions", "command", "breaks"):
            if not project.get(key):
                raise CheckError(f"{name}/project.toml has no {key}")
        if project["tool"] not in FLAGS:
            raise CheckError(f"{name}/project.toml names the tool {project['tool']!r}")
        if set(project["breaks"]) != set(BREAKS.values()):
            raise CheckError(f"{name}/project.toml must break a class of the module and one of a sibling")
        if "pull-request" in project and project["pull-request"] not in project["versions"]:
            raise CheckError(f"{name}/project.toml: a pull request runs {project['pull-request']}, not one of its versions")
        projects[name] = project
    return projects


def cache_settings(project):
    """Maven has no configuration cache; a Gradle project runs with it off and on."""
    return ("off", "on") if project["tool"] == "gradle" else ("off",)


# --- what may differ ------------------------------------------------------------------------------

def flat(text):
    return " ".join(text.split())


def load_differs(path=DIFFERS, references=REFERENCES, projects=None):
    """The entries of the list, each checked against the reference and the names there are. An entry
    without `versions` or `caches` stands for all its projects have."""
    with open(path, "rb") as handle:
        entries = tomllib.load(handle).get("differs", [])
    said = []
    for page in references:
        with open(page, encoding="utf-8") as handle:
            said.append(flat(handle.read()))
    projects = load_projects() if projects is None else projects
    known = {"projects": set(projects), "modes": set(MODES), "builds": set(ALL_BUILDS), "caches": {"off", "on"},
             "versions": {version for project in projects.values() for version in project["versions"]}}
    required = {"kind", "names", "without", "with", "projects", "modes", "builds", "reference"}
    for number, entry in enumerate(entries, 1):
        where = f"differs.toml entry {number} ({entry.get('kind')}, {entry.get('names')})"
        wrong = (set(entry) ^ required) - {"versions", "caches"}
        if wrong:
            raise CheckError(f"{where}: missing or unknown keys {sorted(wrong)}")
        if entry["kind"] not in KINDS:
            raise CheckError(f"{where}: no such kind")
        for field in ("names", *(field for field in known if field in entry)):
            values = entry[field]
            if not isinstance(values, list) or not values or not all(isinstance(value, str) for value in values):
                raise CheckError(f"{where}: {field} must be a list of names")
            if any("*" in value or "?" in value for value in values):
                raise CheckError(f"{where}: a pattern in {field}; name each one")
            if set(values) - known.get(field, set(values)):
                raise CheckError(f"{where}: unknown {field} {sorted(set(values) - known[field])}")
        sentence = flat(entry["reference"])
        if len(sentence.split()) < 6 or not any(sentence in page for page in said):
            raise CheckError(f"{where}: the reference does not say {entry['reference']!r}")
        if not places(entry, projects):
            raise CheckError(f"{where}: none of its projects has such a version or configuration cache")
    return entries


def places(entry, projects):
    """Every build an entry stands for: (project, version, cache, mode, build)."""
    return {(name, version, cache, mode, build)
            for name in entry["projects"]
            for version in projects[name]["versions"] if version in entry.get("versions", [version])
            for cache in cache_settings(projects[name]) if cache in entry.get("caches", [cache])
            for mode in entry["modes"] for build in entry["builds"]}


def listed_by(entries, projects, place, difference):
    """The number of the entry that allows `difference` at `place`, or None."""
    for number, entry in enumerate(entries):
        if (difference["kind"] == entry["kind"] and difference["name"] in entry["names"]
                and difference["without"] == entry["without"] and difference["with"] == entry["with"]
                and place in places(entry, projects)):
            return number
    return None


def unused(entries, projects, uses):
    """What the list allows and no job of a full run needed: each name of an entry at each build it
    stands for. One no longer needed somewhere would hide the same difference there later."""
    used, problems = {}, []
    for use in uses:
        used.setdefault((use["entry"], use["name"]), set()).add(tuple(use["place"]))
    for number, entry in enumerate(entries):
        for name in entry["names"]:
            idle = sorted(places(entry, projects) - used.get((number, name), set()))
            if idle:
                problems.append(f"differs.toml entry {number + 1} ({entry['kind']}, {name}): {len(idle)} of the builds it "
                                f"names did not need it, the first {' '.join(idle[0])}")
    return problems


# --- reading one build ----------------------------------------------------------------------------

GRADLE_TASK = re.compile(r"^> Task (\S+)(?: (UP-TO-DATE|SKIPPED|NO-SOURCE|FROM-CACHE|FAILED))?$")
GRADLE_FAILURE = re.compile(r"^\* What went wrong:\n(.*?)(?=^\* Try:|^\* What went wrong:|\Z)", re.M | re.S)
GRADLE_CACHE = re.compile(r"^Configuration cache entry (\w+)", re.M)
# What Gradle says of the build's own use of it, and what fails a build that fails on warnings.
NOTICES = ("Deprecated Gradle features were used in this build",)
MAVEN_GOAL = re.compile(r"^\[INFO\] --- (\S+:\S+:\S+ \(\S+\) @ \S+) ---$")
MAVEN_SKIPPED = re.compile(r"^\[INFO\] (?:Skipping |Tests are skipped|No tests to run|Not executing )")
MAVEN_FAILURE = re.compile(r"^\[ERROR\] (Failed to execute goal (\S+) (\(\S+\)) on project (\S+?):.*)$", re.M)
MAVEN_MODULE = re.compile(r"^\[INFO\] (\S.*?) \.* (SUCCESS|FAILURE|SKIPPED)(?: \[.*\])?$", re.M)


def gradle_tasks(log):
    """What each task did, from the plain console. A task's header comes back when another task's
    output cut it off, and its outcome is on one of them only."""
    tasks = {}
    for line in log.splitlines():
        match = GRADLE_TASK.match(line)
        if match and (match.group(2) or match.group(1) not in tasks):
            tasks[match.group(1)] = match.group(2) or "executed"
    return tasks


def by_chance(tasks, named):
    """`tasks`, with those a project names in `by-chance` told alike whether they ran or were up to date:
    what they read is written in another order by each build, so two unmodified builds disagree."""
    return {name: "done" if name in named and end in ("executed", "UP-TO-DATE") else end for name, end in tasks.items()}


def gradle_failures(log):
    return sorted(" | ".join(line.strip() for line in block.splitlines() if line.strip())
                  for block in GRADLE_FAILURE.findall(log))


def maven_goals(log):
    """What each goal did, and each module's end. A goal that says it skipped did."""
    goals, current = {}, None
    for line in log.splitlines():
        match = MAVEN_GOAL.match(line)
        if match:
            current = match.group(1)
            goals[current] = "executed"
        elif current and MAVEN_SKIPPED.match(line):
            goals[current] = "SKIPPED"
    for _, goal, execution, module in MAVEN_FAILURE.findall(log):
        plugin, version, name = goal.split(":")[1:]
        short = re.sub(r"^maven-|-maven-plugin$|-plugin$", "", plugin)
        goals[f"{short}:{version}:{name} {execution} @ {module}"] = "FAILED"
    for module, end in MAVEN_MODULE.findall(log):
        goals[f"module {module}"] = end
    return goals


def maven_failures(log):
    return sorted(match[0] for match in MAVEN_FAILURE.findall(log))


def result_files(project):
    """Every JUnit result file of the copy, by path."""
    for directory, names, files in os.walk(project):
        names[:] = [name for name in names if name not in (".git", ".gradle", ".yoriwake")]
        for name in files:
            if name.startswith("TEST-") and name.endswith(".xml"):
                yield os.path.join(directory, name)


def result_stamps(project):
    return {path: (os.stat(path).st_mtime_ns, os.stat(path).st_ino) for path in result_files(project)}


def read_tests(project, before, clean):
    """The tests this build ran, by result directory, class and name: the result files it wrote. One
    an earlier build left says nothing of this one."""
    tests = {}
    for path, stamp in result_stamps(project).items():
        if before.get(path) == stamp:
            continue
        task = os.path.relpath(os.path.dirname(path), project).replace(os.sep, "/")
        suite = ElementTree.parse(path).getroot()
        for stream in ("system-out", "system-err"):
            # That there is any, not which: an application's log holds times.
            if any((element.text or "").strip() for element in suite.iter(stream)):
                tests[f"{task} {suite.get('name')} {stream}"] = "something"
        for case in suite.iter("testcase"):
            end = "passed"
            for child in case:
                if child.tag in ("failure", "error"):
                    end = clean(f"failed: {child.get('type')}: {child.get('message') or ''}".strip())
                elif child.tag == "skipped":
                    end = "skipped"
            name = f"{task} {case.get('classname')}.{case.get('name')}"
            # A retried test has a row for each try.
            tests[name] = f"{tests[name]}, then {end}" if name in tests else end
    return tests


def cleaner(copy):
    """Drops where the copy is: its path is the one thing two copies cannot share."""
    spellings = sorted({copy, os.path.realpath(copy)}, key=len, reverse=True)

    def clean(text):
        for path in spellings:
            text = text.replace(path.encode(), b"<copy>") if isinstance(text, bytes) else text.replace(path, "<copy>")
        return text
    return clean


OUTPUTS = {"gradle": "build", "maven": "target"}


# What a build writes that two unmodified builds do not write alike, or that another item already
# compares. Each has a test, with a file beside it that must not be dropped.
def dropped(path):
    """Whether the output file `path`, relative to the project, is left out of the comparison."""
    parts = path.split("/")
    name = parts[-1]
    # Test results are compared test by test; the files hold times and the host's name.
    if name.startswith("TEST-") and name.endswith(".xml"):
        return True
    if any(part in ("test-results", "surefire-reports", "failsafe-reports") for part in parts[:-1]):
        return True
    # A report's pages repeat its XML, with the time they were written. Its first one is kept, to tell
    # that there is a report (describe).
    if in_a_report(parts) and name != "index.html" and (
            name.endswith(".html") or "jacoco-resources" in parts or "tests" in parts):
        return True
    # Gradle's and the Kotlin plugin's own bookkeeping, not what the build makes.
    if "reports" in parts and any(part in ("problems", "configuration-cache") for part in parts):
        return True
    return any(one == "build" and two in ("tmp", "kotlin") for one, two in zip(parts, parts[1:]))


def in_a_report(parts):
    return any(one in OUTPUTS.values() and two in ("reports", "site") for one, two in zip(parts, parts[1:]))


def digest(data):
    return hashlib.sha256(data).hexdigest()[:16]


def jacoco_report(data):
    """A JaCoCo or Kover XML report's figures, a line for each class: not its sessions, which carry an
    id and the time."""
    figures = {}
    for package in ElementTree.fromstring(data).iter("package"):
        for one in package.iter("class"):
            counters = sorted((counter.get("type"), int(counter.get("covered")), int(counter.get("missed")))
                              for counter in one.findall("counter"))
            figures[one.get("name")] = ", ".join(f"{kind} {covered} of {covered + missed}" for kind, covered, missed in counters)
    return figures


def is_coverage_report(path, data):
    return path.endswith(".xml") and b"<report name=" in data[:2000]


# What two unmodified Android builds do not write alike: java.util.Properties' date comment, and the
# number in the name of a temporary manifest a report quotes.
PROPERTIES_DATE = re.compile(rb"\A((?:#.*\n)?)#\w{3} \w{3} \d\d \d\d:\d\d:\d\d \S+ \d{4}\n")
TEMPORARY_MANIFEST = re.compile(rb"tempAndroidManifest\d+\.xml")


def content(data, clean):
    """What a file holds; an archive is its entries in order and their bytes, not their times, an
    archive inside it as well."""
    if data[:4] == b"PK\x03\x04":
        try:
            with zipfile.ZipFile(io.BytesIO(data)) as archive:
                return digest("\n".join(f"{entry.filename} {content(archive.read(entry), clean)}"
                                        for entry in archive.infolist()).encode())
        except zipfile.BadZipFile:
            pass
    return digest(TEMPORARY_MANIFEST.sub(b"tempAndroidManifest.xml", PROPERTIES_DATE.sub(rb"\1", clean(data))))


def describe(relative, data, clean):
    """What an output file holds, in a form two copies share."""
    # Whether there is any coverage, not which: the report made from it is compared, and counts the
    # project's classes alone, where this file also holds the libraries'.
    if relative.endswith((".exec", ".ic")):
        return "coverage data" if data else "empty"
    if relative.endswith("/index.html") and in_a_report(relative.split("/")):
        return "a page"
    # The XML report's figures again, and three files that hold when they were written: Checkstyle's memory
    # of the sources' own times, Apache RAT's list of the files it read, and the log of Kover's agent.
    if relative.endswith("/jacoco.csv") or relative.split("/")[-1] in ("checkstyle-cachefile", "rat.txt", "coverage-error.log"):
        return "written"
    return content(data, clean)


def output_directories(project, tool):
    """The build's output directory of the root and of each module: beside a build file, so a source
    directory of that name is none."""
    beside = ("build.gradle.kts", "build.gradle", "settings.gradle.kts") if tool == "gradle" else ("pom.xml",)
    for directory, names, files in os.walk(project):
        names[:] = [name for name in names if name not in (".git", ".gradle", ".yoriwake", "src")]
        if OUTPUTS[tool] in names and any(name in files for name in beside):
            names.remove(OUTPUTS[tool])
            yield os.path.join(directory, OUTPUTS[tool])


def read_outputs(project, tool, clean):
    """Every file below the build's output directories, and each coverage report's figures."""
    outputs, reports = {}, {}
    for directory, names, files in os.walk(project):
        names[:] = [name for name in names if name not in (".git", ".gradle", ".yoriwake")]
        relative = os.path.relpath(directory, project).replace(os.sep, "/")
        if OUTPUTS[tool] not in relative.split("/"):
            continue
        for name in files:
            path = f"{relative}/{name}"
            if dropped(path):
                continue
            with open(os.path.join(directory, name), "rb") as handle:
                data = handle.read()
            if is_coverage_report(path, data):
                reports.update({f"{path} {key}": value for key, value in jacoco_report(data).items()})
                outputs[path] = "a report"
            else:
                outputs[path] = describe(path, data, clean)
    return outputs, reports


def cache_report_alone(directory):
    """Whether a build directory holds nothing but Gradle's configuration cache report."""
    files = [os.path.join(where, name) for where, _, names in os.walk(directory) for name in names]
    below = os.path.join(directory, "reports", "configuration-cache", "")
    return bool(files) and all(one.startswith(below) and one.endswith("configuration-cache-report.html") for one in files)


def about_the_cache_report(difference, cache, mode, version):
    """Whether a difference is only that report at the root, which the reference says a run writes. Not in
    `differs.toml`, as Gradle writes it without yoriwake too once an init script reads anything, so there
    the entry would be idle. A disabled build on Gradle 8 has no reason to write one."""
    if (difference["kind"], difference["name"]) != ("left-behind", "build"):
        return False
    pair = (difference["without"], difference["with"])
    return (pair == (CACHE_REPORT, "there") and mode != "disabled") or (
        pair == ("absent", CACHE_REPORT) and cache == "on" and not (mode == "disabled" and version.startswith("8.")))


def left_behind(project, home):
    """What lies at the root, in the user homes, and in any state directory of the tree, by name."""
    names = {name: "there" for name in os.listdir(project)}
    if "build" in names and cache_report_alone(os.path.join(project, "build")):
        names["build"] = CACHE_REPORT
    for directory, inside, _ in os.walk(project):
        for state in [name for name in inside if name in (".gradle", ".yoriwake")]:
            relative = os.path.relpath(os.path.join(directory, state), project).replace(os.sep, "/")
            names.update({f"{relative}/{name}": "there" for name in os.listdir(os.path.join(directory, state))})
        inside[:] = [name for name in inside if name not in (".git", ".gradle", ".yoriwake")]
    for one in (home, os.path.join(home, "gradle")):
        if os.path.isdir(one):
            names.update({f"{os.path.relpath(one, os.path.dirname(home))}/{name}": "there" for name in os.listdir(one)})
    return names


def told_apart(kind, one, two):
    return [{"kind": kind, "name": name, "without": one.get(name, "absent"), "with": two.get(name, "absent")}
            for name in sorted(set(one) | set(two)) if one.get(name, "absent") != two.get(name, "absent")]


def report_of(figure):
    """The report file a figure's name starts with."""
    return figure.split(" ")[0]


def compare(without, having):
    """The differences between two observed builds. Where one ends well and the other fails, its
    tasks, reports and output differ because of that, so only how it failed is told."""
    kinds = KINDS if without["exit"] == having["exit"] else ("exit", "failure")
    found = []
    for kind in kinds:
        one, two = without[kind], having[kind]
        if kind == "report":
            # A whole report missing on one side is told once, as output.
            one = {name: value for name, value in one.items() if report_of(name) in having["output"]}
            two = {name: value for name, value in two.items() if report_of(name) in without["output"]}
        found += told_apart(kind, one, two)
    return found


def lost_tests(without, having):
    """The tests a selecting build should have run: each that fails unmodified must fail there too."""
    return [name for name, end in without["test"].items()
            if "failed: " in end and "failed: " not in having["test"].get(name, "")]


def told(row, difference):
    return (f"{row['project']} on {row['version']}, configuration cache {row['cache']}, {row['mode']}, {row['build']}: "
            f"{difference['kind']} {difference['name']}: without yoriwake {difference['without']}; "
            f"with it {difference['with']}")


# --- one copy -------------------------------------------------------------------------------------

def git(directory, *arguments):
    # One author and date everywhere, so the copies' commits are the same commit.
    env = {**os.environ, "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1",
           "GIT_AUTHOR_DATE": "2026-01-01T00:00:00Z", "GIT_COMMITTER_DATE": "2026-01-01T00:00:00Z"}
    return subprocess.run(["git", "-c", "user.name=sample", "-c", "user.email=sample@example.com", *arguments],
                          cwd=directory, env=env, check=True, capture_output=True, text=True).stdout


def fill_in(text, values):
    for key, value in values.items():
        text = text.replace(f"@{key}@", value)
    return text


def plugin_lines(tool, version, repositories):
    """What stands where a project's files are marked, in the copies with yoriwake."""
    if tool == "maven":
        return {f"<!-- {PLUGIN_MARK} -->":
                "<plugin><groupId>io.github.zeuspizza</groupId><artifactId>yoriwake-maven-plugin</artifactId>"
                f"<version>{version}</version><extensions>true</extensions></plugin>"}
    return {f"// {PLUGIN_MARK}": f'id("io.github.zeuspizza.yoriwake") version "{version}"',
            f"// {REPOSITORY_MARK}": "; ".join(f'maven {{ url = uri("{path}") }}' for path in repositories)}


class Copy:
    """One copy of a project, with homes no other copy reads."""

    def __init__(self, project, version, cache, name, setup, yoriwake=False, downloading=False):
        """`downloading`: it writes the homes every other copy only reads, and is compared with none."""
        self.definition, self.version, self.cache = project, version, cache
        self.setup, self.flags, self.downloading = setup, [], downloading
        self.tool, self.yoriwake = project["tool"], yoriwake
        self.root = os.path.join(setup.work, f"{project['name']}-{version}-{cache}", name)
        self.project, self.home = os.path.join(self.root, "project"), os.path.join(self.root, "home")
        self.gradle_home = os.path.join(setup.dependencies if downloading else self.home, "gradle")
        self.logs = os.path.join(setup.work, "logs", f"{project['name']}-{version}-{cache}-{name}")
        self.clean = cleaner(self.root)
        shutil.rmtree(self.root, ignore_errors=True)
        self.write()

    def write(self):
        marks = plugin_lines(self.tool, self.setup.version, self.setup.repositories)
        seen = set()
        for directory, _, files in os.walk(self.definition["directory"]):
            for name in files:
                source = os.path.join(directory, name)
                relative = os.path.relpath(source, self.definition["directory"])
                if relative == "project.toml":
                    continue
                target = os.path.join(self.project, relative)
                os.makedirs(os.path.dirname(target), exist_ok=True)
                with open(source, "rb") as handle:
                    data = handle.read()
                try:
                    text = fill_in(data.decode(), self.definition["versions"][self.version])
                except UnicodeDecodeError:
                    shutil.copyfile(source, target)
                    continue
                for mark, line in marks.items():
                    if mark in text:
                        seen.add(mark)
                        text = text.replace(mark, line) if self.yoriwake else text
                with open(target, "w", encoding="utf-8") as handle:
                    handle.write(text)
        if seen != set(marks):
            raise CheckError(f"{self.definition['name']} does not mark where yoriwake goes: {sorted(set(marks) - seen)}")
        os.makedirs(os.path.join(self.home, "android", "cache"))
        # On CI, Central's mirror, as the rest of the job's builds ask: the same script in each copy, and in
        # the one that downloads, since Gradle keeps what it knows of a file by the repository it is from.
        mirror = os.environ.get("YORIWAKE_CENTRAL_MIRROR_INIT")
        if mirror and self.tool == "gradle":
            os.makedirs(os.path.join(self.gradle_home, "init.d"), exist_ok=True)
            shutil.copy(mirror, os.path.join(self.gradle_home, "init.d"))
        git(self.project, "init", "-q", "-b", "main")
        git(self.project, "add", ".")
        git(self.project, "commit", "-q", "-m", "the project")

    def command(self, arguments):
        tool = self.setup.distribution(self.tool, self.version)
        if self.tool == "gradle":
            cache = "--configuration-cache" if self.cache == "on" else "--no-configuration-cache"
            # An edit made just before a build can be one Gradle's file watching did not report yet: the
            # broken class is then not compiled, and a copy passes where the other fails.
            return [os.path.join(tool, "bin", "gradle"), "--console=plain", cache, "--no-watch-fs", *arguments]
        settings = os.path.join(self.home, "settings.xml")
        with open(settings, "w", encoding="utf-8") as handle:
            handle.write(self.setup.maven_settings)
        local, tail = os.path.join(self.home, "repository"), [*(self.setup.repositories if self.yoriwake else ()),
                                                            self.setup.maven_repository]
        if self.downloading:
            local = tail.pop()
        return [os.path.join(tool, "bin", "mvn"), "-B", "-Dstyle.color=never", "-s", settings, f"-Dmaven.repo.local={local}",
                *([f"-Dmaven.repo.local.tail={','.join(tail)}"] if tail else []), *arguments]

    def environment(self):
        # Only what a build needs: a flag in the caller's environment is no part of either build.
        kept = {name: os.environ[name] for name in
                ("PATH", "HOME", "JAVA_HOME", "ANDROID_HOME", "LANG", "TMPDIR") if name in os.environ}
        shared = {} if self.downloading else {"GRADLE_RO_DEP_CACHE": self.setup.gradle_cache}
        return {**kept, **shared, "TZ": "UTC", "GRADLE_USER_HOME": self.gradle_home,
                "ANDROID_USER_HOME": os.path.join(self.home, "android"), "MAVEN_SKIP_RC": "true",
                "MAVEN_OPTS": f"-Duser.home={self.home}"}

    def run(self, label, extra=(), command=None):
        """Runs the project's command, or `command`; the exit code and the log."""
        os.makedirs(self.logs, exist_ok=True)
        path = os.path.join(self.logs, f"{label.replace(' ', '-')}.log")
        with open(path, "w", encoding="utf-8") as log:
            try:
                code = subprocess.run(self.command([*(command or self.definition["command"]), *self.flags, *extra]), cwd=self.project, env=self.environment(),
                                      stdout=log, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                                      timeout=BUILD_TIMEOUT).returncode
            except subprocess.TimeoutExpired:
                raise CheckError(f"no end after {BUILD_TIMEOUT} s: {path}") from None
        with open(path, encoding="utf-8", errors="replace") as log:
            return code, log.read()

    def observe(self, label):
        """Runs one build and reads everything it is compared by."""
        before = result_stamps(self.project)
        # A broken build goes on past the failing test on Gradle, which promises no order between tasks
        # that do not need each other: stopped there, two builds of one project had done different ones.
        extra = ["--continue"] if self.tool == "gradle" and label.endswith("broken") else []
        code, log = self.run(label, extra)
        log = self.clean(log)
        gradle = self.tool == "gradle"
        outputs, reports = read_outputs(self.project, self.tool, self.clean)
        failures = gradle_failures(log) if gradle else maven_failures(log)
        status = git(self.project, "status", "--porcelain", "--untracked-files=all").splitlines()
        return {
            "exit": {"build": "passes" if code == 0 else "fails"},
            "failure": {"cause": " || ".join(failures) or "none"},
            "task": by_chance(gradle_tasks(log) if gradle else maven_goals(log), self.definition.get("by-chance", ())),
            "test": read_tests(self.project, before, self.clean),
            "report": reports,
            "output": outputs,
            "console": {notice: "printed" for notice in NOTICES if notice in log},
            "git": {line[3:]: line[:2] for line in status},
            "configuration-cache": {"entry": ", ".join(GRADLE_CACHE.findall(log)) or "none"} if gradle else {},
            "left-behind": left_behind(self.project, self.home),
        }

    def edit(self, which, back=False):
        change = self.definition["breaks"][which]
        path = os.path.join(self.project, change["file"])
        with open(path, encoding="utf-8") as handle:
            text = handle.read()
        old, new = (change["new"], change["old"]) if back else (change["old"], change["new"])
        if text.count(old) != 1:
            raise CheckError(f"{self.definition['name']}: {change['file']} does not hold {old!r} once")
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(text.replace(old, new))

    def delete_output(self):
        """Deletes what `clean` does, the output directories of this copy's modules, and the configuration
        cache's entries: a mode's own flag stores a new one, where an unmodified build has no such flag."""
        for directory in output_directories(self.project, self.tool):
            shutil.rmtree(directory)
        shutil.rmtree(os.path.join(self.project, ".gradle", "configuration-cache"), ignore_errors=True)

    def stop(self):
        if self.tool == "gradle":
            gradle = os.path.join(self.setup.distribution(self.tool, self.version), "bin", "gradle")
            subprocess.run([gradle, "--stop"], cwd=self.project, env=self.environment(),
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def steps(self, steps, restore=True):
        """Every build of `steps`, observed, in order."""
        for step in steps:
            if step not in BREAKS:
                yield step, self.observe(step)
                continue
            broken, restored = BUILDS[step]
            self.edit(BREAKS[step])
            yield broken, self.observe(broken)
            self.edit(BREAKS[step], back=True)
            if restore:
                yield restored, self.observe(restored)


class Setup:
    """What every copy of a run shares, none of it written while a copy builds."""

    def __init__(self, work, dependencies, version, repositories):
        self.work, self.dependencies = os.path.realpath(work), os.path.realpath(dependencies)
        self.version, self.repositories = version, [os.path.realpath(path) for path in repositories]
        self.gradle_cache = os.path.join(self.dependencies, "gradle", "caches")
        self.maven_repository = os.path.join(self.dependencies, "maven")
        central = os.environ.get("YORIWAKE_CENTRAL_MIRROR")
        self.maven_settings = "<settings/>\n" if not central else (
            f"<settings><mirrors><mirror><id>mirror</id><mirrorOf>central</mirrorOf><url>{central}</url></mirror></mirrors></settings>\n")
        for path in self.repositories:
            if not os.path.isdir(path):
                raise CheckError(f"no such repository: {path}")

    def distribution(self, tool, version):
        """The unpacked distribution: the machine's own where it has one, else downloaded once and
        checked."""
        own = os.path.expanduser("~/.gradle")
        if tool == "gradle":
            parent = os.path.join(own, "wrapper", "dists", f"gradle-{version}-bin")
            for hashed in sorted(os.listdir(parent)) if os.path.isdir(parent) else ():
                home = os.path.join(parent, hashed, f"gradle-{version}")
                if os.path.isfile(os.path.join(home, "bin", "gradle")):
                    return home
            url = f"https://services.gradle.org/distributions/gradle-{version}-bin.zip"
        else:
            home = os.path.join(own, "yoriwake-maven-distributions", f"apache-maven-{version}")
            if os.path.isfile(os.path.join(home, "bin", "mvn")):
                return home
            central = os.environ.get("YORIWAKE_CENTRAL_MIRROR", "https://repo.maven.apache.org/maven2").rstrip("/")
            url = f"{central}/org/apache/maven/apache-maven/{version}/apache-maven-{version}-bin.tar.gz"
        directory = os.path.join(self.dependencies, "distributions")
        home = os.path.join(directory, f"gradle-{version}" if tool == "gradle" else f"apache-maven-{version}")
        if not os.path.isdir(home):
            fetch(url, DISTRIBUTIONS.get((tool, version)), directory)
        return home

    def fill(self, project, version):
        """Downloads what the unmodified project needs, and yoriwake where no directory holds it, once:
        a download that fails is then no difference, and no compared build makes one."""
        asked = "" if self.repositories else f"-{self.version}"
        done = os.path.join(self.dependencies, f"filled-{project['name']}-{version}-{fingerprint(project)}{asked}")
        if os.path.exists(done):
            return
        os.makedirs(self.dependencies, exist_ok=True)
        plain = {"gradle": ["help"], "maven": ["validate"]}[project["tool"]]
        for yoriwake, command in ((False, None), *(() if self.repositories else ((True, plain),))):
            copy = Copy(project, version, "off", "download", self, yoriwake, downloading=True)
            for attempt in (1, 2):
                if copy.run(f"yoriwake {yoriwake} attempt {attempt}", command=command)[0] == 0:
                    break
                if attempt == 2:
                    raise CheckError(f"{project['name']} on {version} could not be downloaded or built: {copy.logs}")
                time.sleep(30)
            copy.stop()
        with open(done, "w", encoding="utf-8"):
            pass


def fingerprint(project):
    """A project's own files, by content: an edit downloads again what it needs."""
    parts = []
    for directory, _, files in os.walk(project["directory"]):
        for name in files:
            path = os.path.join(directory, name)
            with open(path, "rb") as handle:
                parts.append(f"{os.path.relpath(path, project['directory'])} {digest(handle.read())}")
    return digest("\n".join(sorted(parts)).encode())


def fetch(url, expected, directory):
    """Unpacks the archive at `url` into `directory`, checked, and whole or not at all."""
    if not expected:
        raise CheckError(f"no checksum is pinned for {url}")
    for attempt in (1, 2):
        try:
            with urllib.request.urlopen(url, timeout=60) as response:
                data = response.read()
            break
        except OSError as error:
            if attempt == 2:
                raise CheckError(f"{url} could not be downloaded: {error}") from error
            time.sleep(30)
    got = hashlib.new("sha512" if len(expected) == 128 else "sha256", data).hexdigest()
    if got != expected:
        raise CheckError(f"{url} is not the file pinned here: {got}")
    os.makedirs(directory, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=directory) as staging:
        if url.endswith(".zip"):
            with zipfile.ZipFile(io.BytesIO(data)) as opened:
                opened.extractall(staging)
        else:
            with tarfile.open(fileobj=io.BytesIO(data)) as opened:
                opened.extractall(staging, filter="data")
        for home in os.listdir(staging):
            launcher = os.path.join(staging, home, "bin", "gradle")
            if os.path.isfile(launcher):
                os.chmod(launcher, 0o755)
            os.rename(os.path.join(staging, home), os.path.join(directory, home))


# --- one job --------------------------------------------------------------------------------------

def check_breaks(project, version, observed):
    """A break counts only where the unmodified build fails the test it is meant for."""
    for step, which in BREAKS.items():
        broken, restored = BUILDS[step]
        expected = project["breaks"][which]["test"]
        if broken in observed and not any(
                name.endswith(" " + expected) and "failed: " in end for name, end in observed[broken]["test"].items()):
            raise CheckError(f"{project['name']} on {version}, {broken}: the unmodified build does not fail {expected}")
        if restored in observed and observed[restored]["exit"]["build"] != "passes":
            raise CheckError(f"{project['name']} on {version}, {restored}: the unmodified build fails")
    for build in ("S1", "S2"):
        if build in observed and observed[build]["exit"]["build"] != "passes":
            raise CheckError(f"{project['name']} on {version}, {build}: the unmodified build fails")


class Job:
    """One project on one version, with the configuration cache off or on."""

    def __init__(self, project, version, cache, setup, steps, restore):
        self.project, self.version, self.cache, self.setup = project, version, cache, setup
        self.steps, self.restore = steps, restore
        self.name = f"{project['name']} on {version}, configuration cache {cache}"

    def observed(self, name, yoriwake=False, flags=(), builds_first=False):
        """Every build of one copy, or None where the build before its first step fails. `builds_first`:
        that build, without the mode's flags, so with yoriwake it records; its output is then deleted."""
        copy = Copy(self.project, self.version, self.cache, name, self.setup, yoriwake)
        try:
            if builds_first:
                if copy.run("before S1")[0] != 0:
                    return None
                copy.delete_output()
            copy.flags = list(flags)
            return dict(copy.steps(self.steps, self.restore))
        finally:
            copy.stop()

    def reference(self, name, builds_first=False, twice=False):
        """The unmodified copy's builds. `twice`: in a second copy as well, and any difference between
        the two is the project's own and stops the check."""
        plain = self.observed(name, builds_first=builds_first)
        if plain is None:
            raise CheckError(f"{self.name}: the unmodified build fails")
        check_breaks(self.project, self.version, plain)
        if twice:
            again = self.observed(name + "-again", builds_first=builds_first)
            if again is None:
                raise CheckError(f"{self.name}: one of two unmodified builds fails")
            differences = [f"{build}: {difference}" for build, seen in plain.items() for difference in compare(seen, again[build])]
            if differences:
                raise CheckError(f"{self.name}: two unmodified builds have {len(differences)} differences: "
                                 + "; ".join(differences[:5]))
        return plain

    def judged(self, mode, plain, seen, entries, projects):
        """The rows of one mode: each build's differences, but for those the list allows."""
        for build, reference in plain.items():
            place = (self.project["name"], self.version, self.cache, mode, build)
            row = {"project": self.project["name"], "version": self.version, "cache": self.cache, "mode": mode,
                   "build": build, "differences": [], "listed": []}
            if seen is None:
                found = told_apart("exit", {"the recording before S1": "passes"}, {"the recording before S1": "fails"})
            else:
                found = compare(reference, seen[build])
                for name in lost_tests(reference, seen[build]) if mode == "selecting" else ():
                    row["differences"].append({"kind": "test", "name": name, "without": reference["test"][name],
                                               "with": "LOST: " + seen[build]["test"].get(name, "left out")})
            for difference in found:
                if about_the_cache_report(difference, self.cache, mode, self.version):
                    continue
                entry = listed_by(entries, projects, place, difference)
                if entry is None:
                    row["differences"].append(difference)
                else:
                    row["listed"].append({"entry": entry, "name": difference["name"], "place": place})
            yield row


def run_job(job, modes, twice, entries, projects):
    """The rows of a job, one per compared build, and what each build did, for a person to read."""
    rows, observations = [], []
    fresh = job.reference("unmodified", twice=twice)
    # A first build that fills the build cache changes the next one, so a mode that recorded before its
    # first step is compared with an unmodified copy that built and deleted as well.
    built = job.reference("unmodified-built", builds_first=True, twice=twice) \
        if job.project.get("build-cache") and set(modes) & set(NEEDS_MAP) else fresh
    for mode in modes:
        reads_map = mode in NEEDS_MAP
        plain = built if reads_map else fresh
        seen = job.observed(mode, True, FLAGS[job.project["tool"]][mode], builds_first=reads_map)
        observations.append({"job": job.name, "mode": mode, "without": plain, "with": seen})
        for row in job.judged(mode, plain, seen, entries, projects):
            rows.append(row)
            print(f"{job.name}, {mode}, {row['build']}: "
                  + (f"{len(row['differences'])} DIFFERENCES" if row["differences"] else "the same")
                  + (f", {len(row['listed'])} listed" if row["listed"] else ""), flush=True)
            for difference in row["differences"]:
                print("  " + told(row, difference), flush=True)
    return rows, observations


def expected_jobs(projects):
    return {(name, version) for name, project in projects.items() for version in project["versions"]}


def judge(directory, entries, projects):
    """What a full run's results leave wrong: a job without a result or a partial one, a difference
    nobody listed, an entry nobody used."""
    problems, uses, jobs = [], [], set()
    for path, _, files in os.walk(directory):
        if "result.json" not in files:
            continue
        with open(os.path.join(path, "result.json"), encoding="utf-8") as handle:
            result = json.load(handle)
        if not result["complete"]:
            problems.append(f"{path} holds a partial run")
        if result["entries"] != entries:
            problems.append(f"{path} was judged by another list")
        jobs |= {tuple(job) for job in result["jobs"]}
        for row in result["rows"]:
            uses += row["listed"]
            problems += [told(row, difference) for difference in row["differences"]]
    for name, version in sorted(expected_jobs(projects) - jobs):
        problems.append(f"{name} on {version} has no result")
    return problems + unused(entries, projects, uses)


def expected_rows(rows, path):
    """How the differences found differ from those the file names, word for word."""
    with open(path, encoding="utf-8") as handle:
        wanted = [line.strip() for line in handle if line.strip() and not line.startswith("#")]
    found = [flat(told(row, difference)) for row in rows for difference in row["differences"]]
    return [f"expected and not found: {line}" for line in wanted if line not in found] \
        + [f"found and not expected: {line}" for line in found if line not in wanted]


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("projects", nargs="*", help="the projects to run; every one by default")
    parser.add_argument("--version", help="yoriwake's version")
    parser.add_argument("--repo", action="append", default=[], help="a Maven repository directory that holds it; else the Portal's or Central's")
    parser.add_argument("--tool-version", help="one of the project's versions; all of them by default")
    parser.add_argument("--modes", default=",".join(MODES))
    parser.add_argument("--steps", default=",".join(STEPS))
    parser.add_argument("--configuration-cache", choices=("off", "on"), help="both by default")
    parser.add_argument("--tier", choices=("full", "pull-request"), default="full",
                        help="pull-request: its projects on one version each, recording and selecting, S1, S2 and the sibling's break")
    parser.add_argument("--expect", help="a file of differences this run must find, each and no other")
    parser.add_argument("--work", default=os.path.join(ROOT, "sandbox", "same-build"))
    parser.add_argument("--dependencies", help="where downloads are kept between runs; below --work by default")
    parser.add_argument("--judge", metavar="DIR", help="read the result.json files of a full run's jobs")
    options = parser.parse_args(argv)
    try:
        projects = load_projects()
        entries = load_differs(projects=projects)
        if options.judge:
            problems = judge(options.judge, entries, projects)
            print("\n".join(problems) or "every job's builds do what they do without yoriwake")
            print(f"{len(entries)} listed differences")
            return 1 if problems else 0
        if not options.version:
            parser.error("--version is required")
        short = options.tier == "pull-request"
        chosen = options.projects or [name for name in projects if not short or projects[name].get("pull-request")]
        modes, steps = options.modes.split(","), options.steps.split(",")
        for given, known in ((chosen, projects), (modes, MODES), (steps, STEPS)):
            if set(given) - set(known):
                parser.error(f"unknown: {sorted(set(given) - set(known))}")
        # Only a run of everything can say that the list allows more than the builds need.
        complete = modes == list(MODES) and steps == list(STEPS) and not options.configuration_cache and not short
        if short:
            modes, steps = ["recording", "selecting"], ["S1", "S2", "S4"]
        setup = Setup(options.work, options.dependencies or os.path.join(options.work, "dependencies"),
                      options.version, options.repo)
        rows, jobs, observations = [], [], []
        for name in chosen:
            project = projects[name]
            versions = [options.tool_version] if options.tool_version else \
                [project["pull-request"]] if short else list(project["versions"])
            for version in versions:
                if version not in project["versions"]:
                    raise CheckError(f"{name} has no version {version}")
                caches = ["off"] if short else [options.configuration_cache] if options.configuration_cache else cache_settings(project)
                started = time.monotonic()
                setup.fill(project, version)
                for cache in caches:
                    job = Job(project, version, cache, setup, steps, not short)
                    found, seen = run_job(job, modes, complete, entries, projects)
                    rows += found
                    observations += seen
                jobs.append([name, version])
                print(f"{name} {version}: {time.monotonic() - started:.0f} s", flush=True)
    except CheckError as error:
        print(f"ERROR: {error}")
        return 2
    with open(os.path.join(setup.work, "result.json"), "w", encoding="utf-8") as handle:
        json.dump({"version": options.version, "complete": complete, "jobs": jobs, "entries": entries, "rows": rows}, handle, indent=1)
    with open(os.path.join(setup.work, "logs", "observations.json"), "w", encoding="utf-8") as handle:
        json.dump(observations, handle)
    print(f"{len(entries)} listed differences")
    if options.expect:
        problems = expected_rows(rows, options.expect)
        print("\n".join(problems) or "exactly the differences expected")
        return 1 if problems else 0
    return 1 if any(row["differences"] for row in rows) else 0


if __name__ == "__main__":
    sys.exit(main())
