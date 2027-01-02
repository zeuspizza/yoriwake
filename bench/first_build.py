"""A project's first build of a sweep: a clean one with yoriwake applied and no arm chosen.

It is the discarded run that leaves the daemon warm for the timed arms, and the only build of a sweep
where nothing the project builds for itself exists yet: every later one finds the jars of the build
before it. When it fails, the same clean build runs without yoriwake, which says whose failure it is:

* `ok`: it passed.
* `fails-only-with-yoriwake`: the build without yoriwake passed or got further. The sweep goes on,
  after a build that reached the tests, and ends red.
* `known-failures-with-yoriwake`: as that, and every test that failed in every build with yoriwake is of a
  class the project's file lists. The merge gives it, from `failed_tests`; the sweep does not end red.
* `fails-without-yoriwake`: the project is broken by itself. A finding about the project; the sweep
  does not end red for it.
* `passed-again`: the build failed once its test task had started, and a third build, with yoriwake,
  got as far as the one without it: a test that fails now and then.
* `undecided`: a failure of neither: a dependency that did not resolve, a task the harness names and
  the build lacks, a build without yoriwake that was killed as stalled or ran no measured test.

How far a build got is one of four: before the tests, in the test task other than through failing
tests, failing tests, passed. Which tests failed in each build is not compared; those of a build with yoriwake
are named in `failed_tests`, null for a build whose failures could not all be read.
"""

import json
import os
import re
import shutil
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from process import STALLED  # noqa: E402

OK, OWN, PROJECT = "ok", "fails-only-with-yoriwake", "fails-without-yoriwake"
PASSED_AGAIN, UNDECIDED = "passed-again", "undecided"
KNOWN = "known-failures-with-yoriwake"
BEFORE_TESTS, TESTS = "before-tests", "tests"
# The exit status of a run whose project reaches its tests neither with yoriwake nor without, and of
# nothing else; the others are listed at `run.EMPTY_PICK`.
PROJECT_BROKEN = 5

# The tools' own state, which a clean build does not need gone: the maps of other tasks lie in it.
STATE_DIRECTORIES = {".git", ".gradle", ".kotlin", ".yoriwake"}
WENT_WRONG = re.compile(r"^\* What went wrong:$", re.M)
FAILED_COUNT = re.compile(r"^\d+ tests? completed, (\d+) failed\b", re.M)
CAUSE = re.compile(r"^\* What went wrong:\n(.*?)(?=^\* |\n\n|\Z)", re.M | re.S)


def outputs(checkout, names):
    """The untracked files and directories in a build output directory, one of `names`. Each entry
    as git lists it, never the directory around it, which may hold tracked files. No build script is
    asked for beside it: a module configured from the root has none, and others name theirs after
    the module."""
    listed = subprocess.run(["git", "-C", checkout, "ls-files", "-z", "--others", "--directory"],
                            capture_output=True, check=True).stdout.decode("utf-8", "surrogateescape")
    return sorted(entry for entry in filter(None, listed.split("\0"))
                  if not set(entry.split("/")) & STATE_DIRECTORIES
                  and set(entry.split("/")[:-1]) & names)


def clean(checkout, names, remove=shutil.rmtree):
    """Removes what earlier builds of this checkout made, and a stored configuration, which would
    skip the configuration this build is asked about."""
    for entry in outputs(checkout, names):
        path = os.path.join(checkout, entry.rstrip("/"))
        if os.path.isdir(path) and not os.path.islink(path):
            remove(path)
        else:
            os.remove(path)
    stored = os.path.join(checkout, ".gradle", "configuration-cache")
    if os.path.isdir(stored):
        remove(stored)


def cause(log_path):
    """What the failed build's log says went wrong, on one line of at most 300 characters."""
    try:
        with open(log_path, encoding="utf-8", errors="replace") as handle:
            log = handle.read()
    except OSError:
        return None
    found = CAUSE.search(log)
    text = (found.group(1) if found
            else next((line for line in log.splitlines() if line.startswith("[ERROR]")), ""))
    return " ".join(text.split())[:300] or None


def failed_tests(log_path, failed):
    """The names of the tests that failed in a build that ended through failing tests and nothing else,
    sorted, or None when they may not say all that failed: another task can fail after the test task, as
    yoriwake's own decode does, and a report that cannot be read is left out of `failed` unsaid, so its
    size must be the count Gradle prints."""
    try:
        with open(log_path, encoding="utf-8", errors="replace") as handle:
            log = handle.read()
    except OSError:
        return None
    counts = FAILED_COUNT.findall(log)
    if len(WENT_WRONG.findall(log)) != 1 or not failed or len(counts) != 1 or int(counts[0]) != len(failed) or not all(cls for cls, _ in failed):
        return None
    return sorted(f"{cls}::{name}" for cls, name in failed)


def _listed(test, known):
    """The class of `known` a failed test belongs to, a nested class to the one around it, or None."""
    cls = test.partition("::")[0]
    return next((name for name in known if cls == name or cls.startswith(name + "$")), None)


def only_known_failures(record, known):
    """Whether yoriwake alone fails this build and only through tests of the classes in `known`: every
    build made with it ended through failing tests, all of them read."""
    if record.get("status") != OWN or record.get("phase") != TESTS:
        return False
    named = record.get("failed_tests") or {}
    builds = [named.get(label) for label in record.get("seconds") or {} if label != "without"]
    return bool(builds) and all(tests and all(_listed(test, known) for test in tests) for tests in builds)


def reasons(record, known):
    """`{class: reason}` of the listed classes that failed."""
    found = {_listed(test, known) for tests in record["failed_tests"].values() for test in tests}
    return {name: known[name] for name in sorted(found)}


def project_broken(record):
    """Whether the project reaches its tests neither with yoriwake nor without: nothing of it can be
    measured, and that is its own state."""
    return record["status"] == PROJECT and record["phase"] == BEFORE_TESTS


def exit_status(record, reached):
    """A run's exit status after its first build: None to go on, over a daemon a build warmed."""
    if reached:
        return None
    return PROJECT_BROKEN if project_broken(record) else 1


def opens_the_sweep(capture_only, paired, control):
    """Whether a run that captures makes the project's first build: not one that follows the shared
    arm's (a paired arm, or a capture in its job), nor a control, whose plugin is broken on purpose."""
    return not (capture_only or paired or control)


# How far a build got, the furthest last.
BEFORE, IN_TEST_TASK, FAILING_TESTS, PASSED = range(4)


def check(build, ran, tests_failed, download_failed, surroundings):
    """`(record, reached)`: how the first build ended, and whether the last build made reached the
    tests, so left the daemon warm.

    `build(label, with_yoriwake)` makes one clean build and returns `(code, seconds, log)`. Of a
    log, `ran` says whether the build reached the tests, `tests_failed` whether it failed through
    failing tests, `download_failed` whether through a download in transit alone, and
    `surroundings`, asked of the build without yoriwake, whether through anything that is not the
    project's own state.
    """
    seconds = {}

    def one(label, with_yoriwake):
        code, took, log = build(label, with_yoriwake)
        seconds[label] = took
        got = (BEFORE if not ran(log) else PASSED if code == 0
               else FAILING_TESTS if code != STALLED and tests_failed(log) else IN_TEST_TASK)
        return got, code, log

    got, code, log = one("with", True)
    if got == PASSED:
        return {"status": OK, "seconds": seconds}, True
    record = {"phase": TESTS if got > BEFORE else BEFORE_TESTS, "seconds": seconds,
              "cause": cause(log) or ("the build passed without running the measured tests"
                                      if code == 0 else "the log names no cause")}
    plain, plain_code, plain_log = one("without", False)
    if download_failed(log) or plain_code == STALLED or (
            plain == BEFORE and (plain_code == 0 or surroundings(plain_log))):
        return {"status": UNDECIDED, **record}, plain > BEFORE
    if got >= plain:
        return {"status": PROJECT, **record}, plain > BEFORE
    if got == BEFORE:
        return {"status": OWN, **record}, True
    again, _, again_log = one("again", True)
    status = (PASSED_AGAIN if again >= plain
              else UNDECIDED if download_failed(again_log) else OWN)
    return {"status": status, **record}, again > BEFORE


def record_path(scratch):
    """Where a run keeps its first build's record as soon as it is known: a run that then stops, as
    one whose capture yoriwake breaks too, writes no results file."""
    return os.path.join(scratch, "first-build.json")


def write_record(scratch, record):
    with open(record_path(scratch), "w", encoding="utf-8") as handle:
        json.dump(record, handle)


def read_record(scratch):
    """The record the last run in `scratch` kept, or None."""
    try:
        with open(record_path(scratch), encoding="utf-8") as handle:
            return json.load(handle)
    except (OSError, ValueError):
        return None


def forget_record(scratch):
    if os.path.isfile(record_path(scratch)):
        os.remove(record_path(scratch))
