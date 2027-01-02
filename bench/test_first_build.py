"""Tests for `first_build.py`: a project's first build of a sweep is a clean one with yoriwake, and a
failure is yoriwake's only when the build without it does better.

Cases return a count of failed checks; one `test_*` entry point asserts.

    python3 bench/test_first_build.py
"""

import os
import subprocess
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import first_build  # noqa: E402
import merge  # noqa: E402
import run  # noqa: E402


def fail(message):
    print(f"  FAIL: {message}")
    return 1


# How a fake build ends: its exit code, then what its log says.
RAN, TESTS_FAILED, DOWNLOAD, SURROUNDINGS = "ran", "tests-failed", "download", "surroundings"
PASSED, RAN_NOTHING = (0, RAN), (0,)
FAILED_TESTS, FAILED_IN_TASK, FAILED_BEFORE = (1, RAN, TESTS_FAILED), (1, RAN), (1,)
NO_DOWNLOAD, NOT_ITS_OWN = (1, DOWNLOAD, SURROUNDINGS), (1, SURROUNDINGS)
STALLED, STALLED_IN_TASK = (first_build.STALLED,), (first_build.STALLED, RAN)


def _check(**builds):
    """`first_build.check` over fake builds by label; one asked for and not given raises."""
    asked = []

    def build(label, with_yoriwake):
        asked.append((label, with_yoriwake))
        return builds[label][0], 10.0, label

    says = lambda what: lambda log: what in builds[log][1:]  # noqa: E731
    record, reached = first_build.check(build, says(RAN), says(TESTS_FAILED), says(DOWNLOAD),
                                        says(SURROUNDINGS))
    return record, reached, asked


def case_whose_failure_it_is_is_read_from_the_build_without_yoriwake():
    failures = 0
    for why, builds, status, reached in (
            ("a build that passes", {"with": PASSED}, first_build.OK, True),
            ("a build broken before the tests by yoriwake",
             {"with": FAILED_BEFORE, "without": PASSED}, first_build.OWN, True),
            # The project's own failing tests must not cover for a build yoriwake broke earlier.
            ("a build broken before the tests, of a project with failing tests",
             {"with": FAILED_BEFORE, "without": FAILED_TESTS}, first_build.OWN, True),
            ("a test task broken before its tests, of a project with failing tests",
             {"with": FAILED_IN_TASK, "without": FAILED_TESTS, "again": FAILED_IN_TASK},
             first_build.OWN, True),
            ("a test task killed, of a project with failing tests",
             {"with": STALLED_IN_TASK, "without": FAILED_TESTS, "again": STALLED_IN_TASK},
             first_build.OWN, True),
            ("a test task killed once, of a project with failing tests",
             {"with": STALLED_IN_TASK, "without": FAILED_TESTS, "again": FAILED_TESTS},
             first_build.PASSED_AGAIN, True),
            ("a build that ran no test, alone", {"with": RAN_NOTHING, "without": PASSED},
             first_build.OWN, True),
            ("a killed build that passes without yoriwake", {"with": STALLED, "without": PASSED},
             first_build.OWN, True),
            ("a project that does not build", {"with": FAILED_BEFORE, "without": FAILED_BEFORE},
             first_build.PROJECT, False),
            ("a project with failing tests", {"with": FAILED_TESTS, "without": FAILED_TESTS},
             first_build.PROJECT, True),
            ("tests failing with yoriwake twice",
             {"with": FAILED_TESTS, "without": PASSED, "again": FAILED_TESTS}, first_build.OWN, True),
            ("a build broken worse the second time",
             {"with": FAILED_TESTS, "without": PASSED, "again": FAILED_BEFORE}, first_build.OWN, False),
            ("a test that failed once", {"with": FAILED_TESTS, "without": PASSED, "again": PASSED},
             first_build.PASSED_AGAIN, True),
            ("a download that failed with yoriwake", {"with": NO_DOWNLOAD, "without": PASSED},
             first_build.UNDECIDED, True),
            ("a download that failed in the third build",
             {"with": FAILED_TESTS, "without": PASSED, "again": NO_DOWNLOAD},
             first_build.UNDECIDED, False),
            ("a dependency that did not resolve without it",
             {"with": FAILED_BEFORE, "without": NOT_ITS_OWN}, first_build.UNDECIDED, False),
            # Resolution yoriwake breaks is its own: only the build without it is excused by one.
            ("a dependency that did not resolve with yoriwake alone",
             {"with": NOT_ITS_OWN, "without": PASSED}, first_build.OWN, True),
            ("a measured task that runs in neither build",
             {"with": RAN_NOTHING, "without": RAN_NOTHING}, first_build.UNDECIDED, False),
            ("a download that failed in the test task", {"with": (1, RAN, DOWNLOAD), "without": PASSED},
             first_build.UNDECIDED, True),
            ("a project whose tests fail over a dependency",
             {"with": FAILED_TESTS, "without": (1, RAN, TESTS_FAILED, SURROUNDINGS)},
             first_build.PROJECT, True),
            ("a third build that ran no test",
             {"with": FAILED_TESTS, "without": PASSED, "again": RAN_NOTHING}, first_build.OWN, False),
            ("a killed build without it", {"with": FAILED_BEFORE, "without": STALLED},
             first_build.UNDECIDED, False)):
        record, warm, asked = _check(**builds)
        if record["status"] != status or warm != reached:
            failures += fail(f"{why}: {record['status']}, tests reached {warm}")
        if [label for label, _ in asked] != list(builds) or \
                any(on != (label != "without") for label, on in asked):
            failures += fail(f"{why} made the builds {asked}")
        if list(record["seconds"]) != list(builds):
            failures += fail(f"{why} recorded the seconds of {record['seconds']}")
        wanted = (None if reached else first_build.PROJECT_BROKEN
                  if why == "a project that does not build" else 1)
        if first_build.exit_status(record, warm) != wanted:
            failures += fail(f"{why}: the run exits {first_build.exit_status(record, warm)}")
        cause = (None if status == first_build.OK else
                 "the build passed without running the measured tests" if builds["with"] == RAN_NOTHING
                 else "the log names no cause")
        if record.get("cause") != cause:
            failures += fail(f"{why} has the cause {record.get('cause')!r}")
    return failures


def case_only_the_shared_arm_makes_the_first_build():
    return sum(fail(f"capture-only {capture}, paired {paired}, control {control}: {makes}")
               for capture, paired, control in ((False, False, False), (True, False, False),
                                                (False, True, False), (False, False, True))
               for makes in [first_build.opens_the_sweep(capture, paired, control)]
               if makes == (capture or paired or control))


def case_a_log_says_why_a_build_failed():
    failures = 0
    with tempfile.TemporaryDirectory() as root:
        log = os.path.join(root, "build.log")
        for text, tests, outside in (
                ("> There were failing tests. See the report at: file:///x\n", True, False),
                ("[ERROR] Failed to execute goal: There are test failures.\n", True, False),
                ("Execution failed for task ':a:compileJava'.\n> Compilation failed\n", False, False),
                ("> Could not resolve org.x:y:1.\n", False, True),
                ("> Could not find org.x:y:1.\n", False, True),
                ("[ERROR] Could not transfer artifact org.x:y:pom:1\n", False, True),
                ("Initialization script '/x/task-times.init.gradle' line: 3\n", False, True),
                ("Task 'tset' not found in project ':a'.\n", False, True)):
            with open(log, "w", encoding="utf-8") as handle:
                handle.write(text)
            said = (run.log_says(run.TESTS_FAILED, log), run.log_says(run.SURROUNDINGS, log))
            if said != (tests, outside):
                failures += fail(f"{text!r} reads as failing tests, surroundings {said}")
    return failures


def case_the_cause_is_what_the_log_says_went_wrong():
    failures = 0
    with tempfile.TemporaryDirectory() as root:
        log = os.path.join(root, "build.log")
        for text, wanted in (
                ("> Task :a FAILED\n\n* What went wrong:\nExecution failed for task ':a'.\n"
                 "> no such file\n\n* Try:\n> Run with --stacktrace\n",
                 "Execution failed for task ':a'. > no such file"),
                ("[INFO] x\n[ERROR] Failed to execute goal\n", "[ERROR] Failed to execute goal"),
                ("* What went wrong:\n" + "x" * 400 + "\n\n", "x" * 300), ("killed\n", None)):
            with open(log, "w", encoding="utf-8") as handle:
                handle.write(text)
            if first_build.cause(log) != wanted:
                failures += fail(f"{text!r} reads as {first_build.cause(log)!r}")
        if first_build.cause(os.path.join(root, "absent")) is not None:
            failures += fail("a log that is not there names a cause")
    return failures


def _write(root, *relative):
    for name in relative:
        path = os.path.join(root, name)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write("x")


def _checkout(root):
    """A checkout after a build: outputs of modules with a build script, with one named after the
    module and with none; a `build` package and an output directory holding tracked files; and the
    state a clean build keeps."""
    subprocess.run(["git", "init", "--quiet", root], check=True)
    _write(root, ".gitignore", "build.gradle", "lib/build.gradle.kts", "core/core.gradle",
           "clients/A.java", "lib/src/build/A.java", "tools/build/tracked.txt")
    with open(os.path.join(root, ".gitignore"), "w", encoding="utf-8") as handle:
        handle.write("build/\n.gradle/\nlocal.properties\n")
    subprocess.run(["git", "-C", root, "add", "--force", "."], check=True)
    _write(root, "build/x.jar", "lib/build/libs/lib.jar", "core/build/libs/core.jar",
           "clients/build/libs/clients.jar", "tools/build/out.jar", "tools/build/libs/t.jar",
           "local.properties", ".gradle/configuration-cache/entry",
           ".gradle/yoriwake/lib-test-1/coverage.tsv", ".gradle/yoriwake/other-test-1/coverage.tsv",
           ".yoriwake/build/kept")
    return root


def _present(root):
    found = {os.path.relpath(os.path.join(at, name), root).replace(os.sep, "/")
             for at, _, names in os.walk(root) for name in names}
    return {name for name in found if not name.startswith(".git/")}


KEPT = {".gitignore", "build.gradle", "lib/build.gradle.kts", "core/core.gradle", "clients/A.java",
        "lib/src/build/A.java", "tools/build/tracked.txt", "local.properties",
        ".gradle/yoriwake/other-test-1/coverage.tsv", ".yoriwake/build/kept"}


def case_a_clean_build_finds_no_output_and_no_stored_configuration():
    with tempfile.TemporaryDirectory() as root:
        _checkout(root)
        first_build.clean(root, {"build"})
        wanted = KEPT | {".gradle/yoriwake/lib-test-1/coverage.tsv"}
        if _present(root) != wanted:
            return fail(f"cleaning changed {sorted(_present(root) ^ wanted)}")
    return 0


def case_each_build_is_clean_and_only_the_second_goes_without_yoriwake():
    """`run.run_first_build` over a fake Gradle that leaves a jar and a map, as a sample that
    applies the plugin itself does in every build, and reruns after a failed download."""
    failures, asked, seen, failing = 0, [], [], []
    project = {"name": "demo", "module": "lib"}
    jar = "lib/build/libs/lib.jar"
    real = run._build_once
    pause, run.network_retry_pause = run.network_retry_pause, lambda why: 0
    with tempfile.TemporaryDirectory() as root, tempfile.TemporaryDirectory() as scratch:
        _checkout(root)

        def once(checkout, _project, args, log, _timeout):
            asked.append(args)
            if os.path.exists(os.path.join(checkout, "lib/build")):
                seen.append("a build found an earlier one's jars")
            _write(checkout, jar, ".gradle/yoriwake/lib-test-1/coverage.tsv")
            with open(log, "w", encoding="utf-8") as handle:
                handle.write("* What went wrong:\nCould not GET 'x'.\n" if len(asked) == 1 else
                             "* What went wrong:\nno jar\n" if len(asked) == 2 else
                             "> Task :lib:test\n")
            return ((1 if len(asked) < 3 else 0), 5.0), {}

        run._build_once = once
        try:
            record, reached, answer = run.run_first_build(
                root, project, run.Seams(project, root), scratch, ":lib:test",
                lambda since, log: failing.append(log))
        finally:
            run._build_once, run.network_retry_pause = real, pause
        failures += sum(fail(message) for message in seen)
        if record != {"status": first_build.OWN, "phase": first_build.BEFORE_TESTS,
                      "seconds": {"with": 5.0, "without": 5.0}, "cause": "no jar"} or not reached:
            failures += fail(f"the record: {record}, tests reached {reached}")
        # The one build that reached the tests went without yoriwake, and is not the first build.
        if failing or answer:
            failures += fail(f"a build without yoriwake answered for the first build: {failing}")
        if first_build.read_record(scratch) != record:
            failures += fail(f"a run that stops now keeps {first_build.read_record(scratch)}")
        first_build.forget_record(scratch)
        if first_build.read_record(scratch) is not None:
            failures += fail("a forgotten record is read")
        if [run.INIT_SCRIPT in args for args in asked] != [True, True, False]:
            failures += fail(f"the builds applied yoriwake as {asked}")
        elif ["-Pyoriwake.disabled" in args for args in asked] != [False, False, True]:
            failures += fail(f"a project applying the plugin itself is not switched off: {asked}")
        if any("--rerun-tasks" not in args or ":lib:test" not in args for args in asked):
            failures += fail(f"a build may skip the tests: {asked}")
        if any("configuration-cache" in arg for args in asked for arg in args):
            failures += fail(f"the project's own configuration cache setting is replaced: {asked}")
        if _present(root) != KEPT | {jar}:
            failures += fail(f"the capture starts from {sorted(_present(root) ^ KEPT)}")
    with open(os.path.join(run.ROOT, "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle",
                           "SettingsCatalog.kt"), encoding="utf-8") as handle:
        if 'const val DISABLED = "yoriwake.disabled"' not in handle.read():
            failures += fail("the plugin's own switch is no longer yoriwake.disabled")
    return failures


def case_the_record_names_the_tests_that_failed_with_yoriwake_or_says_it_cannot():
    failures = 0
    real = run.gradle
    a, b = ("p.A", "x"), ("p.B$N", "y")
    wrong = "* What went wrong:\nExecution failed for task ':lib:{}'.\n> {}\n\n"
    counted = ("> Task :lib:test\n7 tests completed, {} failed, 1 skipped\n"
               + wrong.format("test", "There were failing tests"))
    passed = "> Task :lib:test\n"
    crashed = passed + "7 tests completed, 1 failed\n" + wrong.format("test", "Process finished with exit 134")
    for what, builds, wanted in (
            ("both builds read", ((1, counted.format(2), {a, b}), (0, passed, set()), (1, counted.format(1), {a})),
             {"with": ["p.A::x", "p.B$N::y"], "again": ["p.A::x"]}),
            # A report that could not be read is missing from the names, and from nothing else.
            ("fewer names than failures", ((1, counted.format(2), {a}), (0, passed, set()), (1, counted.format(1), {a})),
             {"with": None, "again": ["p.A::x"]}),
            ("another task that failed beside the tests",
             ((1, counted.format(1) + wrong.format("yoriwakeDecodeTest", "no map"), {a}), (0, passed, set()),
              (1, counted.format(1), {a})), {"with": None, "again": ["p.A::x"]}),
            ("no count", ((1, passed + wrong.format("test", "There were failing tests"), {a}), (0, passed, set()),
                          (1, counted.format(1), {a})), {"with": None, "again": ["p.A::x"]}),
            ("a failure without its class", ((1, counted.format(1), {(None, "x")}), (0, passed, set()),
                                             (1, counted.format(1), {a})), {"with": None, "again": ["p.A::x"]}),
            ("a test task that did not end through failing tests",
             ((1, counted.format(1), {a}), (0, passed, set()), (1, crashed, {a})), {"with": ["p.A::x"], "again": None}),
            ("a build that passed", ((0, passed, set()),), None)):
        project, left = {"name": "demo", "module": "lib"}, iter(builds)
        answers = {}
        with tempfile.TemporaryDirectory() as root, tempfile.TemporaryDirectory() as scratch:
            _checkout(root)

            def gradle(checkout, _project, args, log, before_rerun=None):
                code, text, answers[log] = next(left)
                with open(log, "w", encoding="utf-8") as handle:
                    handle.write(text)
                return code, 5.0

            run.gradle = gradle
            try:
                record = run.run_first_build(root, project, run.Seams(project, root), scratch, ":lib:test",
                                             lambda since, log: (set(), answers[log]))[0]
            finally:
                run.gradle = real
        if record.get("failed_tests") != wanted:
            failures += fail(f"{what}: {record}")
    return failures


def case_the_first_build_says_which_tests_failed_in_it():
    """Each build with yoriwake that reached the tests answers, read before the next one's clean; one
    that was killed as stalled answers nothing."""
    failures = 0
    real = run.gradle
    for codes, expected in (((0,), ["with"]), ((1, 0, 0), ["with", "again"]),
                            ((run.STALLED, 0, 0), ["again"]), ((run.STALLED, 1, run.STALLED), [])):
        project, builds = {"name": "demo", "module": "lib"}, iter(codes)
        with tempfile.TemporaryDirectory() as root, tempfile.TemporaryDirectory() as scratch:
            _checkout(root)

            def gradle(checkout, _project, args, log, before_rerun=None):
                _write(checkout, "lib/build/test-results/test/T.xml")
                with open(log, "w", encoding="utf-8") as handle:
                    handle.write("> Task :lib:test\nThere were failing tests\n")
                return next(builds), 5.0

            def read(since, log):
                there = os.path.exists(os.path.join(root, "lib/build/test-results/test/T.xml"))
                return os.path.basename(log) if there else "no results"

            run.gradle = gradle
            try:
                answer = run.run_first_build(root, project, run.Seams(project, root), scratch,
                                             ":lib:test", read)[2]
            finally:
                run.gradle = real
        if answer != [f"first-build-{label}.log" for label in expected]:
            failures += fail(f"builds that ended {codes} answered {answer}, expected {expected}")
    return failures


POM = """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <groupId>g</groupId>
  <artifactId>a</artifactId>
  <version>1</version>
</project>
"""


def case_a_maven_build_without_yoriwake_does_not_load_its_extension():
    failures, poms, stale = 0, [], []
    project = {"name": "m", "build": "maven"}
    real = run.gradle
    with tempfile.TemporaryDirectory() as root, tempfile.TemporaryDirectory() as scratch:
        subprocess.run(["git", "init", "--quiet", root], check=True)
        pom = os.path.join(root, "pom.xml")
        with open(pom, "w", encoding="utf-8") as handle:
            handle.write(POM)
        subprocess.run(["git", "-C", root, "add", "."], check=True)
        subprocess.run(["git", "-C", root, "-c", "user.email=b@e", "-c", "user.name=b", "commit",
                        "--quiet", "-m", "x"], check=True)
        run.maven_build.stage(root, project)

        def read():
            with open(pom, encoding="utf-8") as handle:
                return handle.read()

        staged = read()

        def gradle(_checkout, _project, args, log, before_rerun=None):
            poms.append(read())
            if os.path.exists(os.path.join(root, "target")):
                stale.append("a Maven build found an earlier one's output")
            _write(root, "target/classes/A.class")
            open(log, "w", encoding="utf-8").close()
            return 1, 1.0

        run.gradle = gradle
        try:
            run.run_first_build(root, project, run.Seams(project, root), scratch, ":test",
                                lambda since, log: None)
        finally:
            run.gradle = real
        failures += sum(fail(message) for message in stale)
        plugin = run.maven_build.PLUGIN_ARTIFACT
        if len(poms) != 2 or plugin not in poms[0] or plugin in poms[1]:
            failures += fail(f"the build without yoriwake reads {poms[1:]}")
        elif "<skipTests>" not in poms[1]:
            failures += fail(f"the build without yoriwake runs no test: {poms[1]}")
        if read() != staged:
            failures += fail(f"the arms start from {read()}")
    return failures


def case_the_workflows_read_the_statuses_this_module_and_the_merge_write():
    failures = 0
    folder = os.path.join(run.ROOT, ".github", "workflows")
    for name, needles in (
            ("sweep-project.yml", ("      broken: ${{ steps.record.outputs.broken }}\n",
                                   "        if: ${{ !inputs.replay_only && steps.record.outputs.broken "
                                   "!= 'true' }}\n",
                                   "        if: failure() || steps.record.outputs.broken == 'true'\n",
                                   "      - if: failure() || steps.record.outputs.broken == 'true'\n",
                                   "        if: steps.deps.outputs.name != '' && "
                                   "steps.record.outputs.broken != 'true'\n",
                                   f'[ "$code" = {first_build.PROJECT_BROKEN} ]',
                                   f"--arg status {merge.PROJECT_BROKEN} --arg cause {first_build.PROJECT}")),
            ("sweep.yml", (f'select(.value.status == "{first_build.OWN}")',
                           f'select(.value.status == "{first_build.KNOWN}")',
                           f'.status != "{merge.EXPECTED}"', f'select(.status == "{merge.EXPECTED}")',
                           f'.status != "{merge.PROJECT_BROKEN}"',
                           f')" = {merge.PROJECT_BROKEN} ]',
                           '[ "${#unbuilt[@]}" -eq 0 ]',
                           '[ "${#declared[@]}" -gt 0 ] || [ "${#broken[@]}" -gt 0 ]'))):
        with open(os.path.join(folder, name), encoding="utf-8") as handle:
            text = handle.read()
        failures += sum(fail(f"{name} does not hold {needle}") for needle in needles
                        if needle not in text)
    return failures


def test_first_build():
    failures = 0
    for name, case in sorted(globals().items()):
        if name.startswith("case_"):
            print(name)
            failures += case()
    assert failures == 0, f"{failures} check(s) failed"


if __name__ == "__main__":
    test_first_build()
    print("ok")
