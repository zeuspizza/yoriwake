"""Guards for the shell steps a cross-OS job depends on.

Written because the steps these replace could both fail open. `find` printed nothing and the job
carried on; `sed` exited 0 when its pattern matched nothing, so a mutation step that did nothing
left the assertion reporting "ran but did not fail" -- a message about the tests rather than about
the step that broke.

It also checks that every workflow pins its actions by commit SHA, so a moved tag cannot change
what CI runs.

The style is this repository's: cases return a count of failed checks rather than asserting, because
a function that asserted would be collected by pytest and pass however many checks failed. One
`test_*` entry point asserts, so a pytest run sees exactly one test.

    python .github/test_ci.py
"""

import concurrent.futures
import contextlib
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
import unittest.mock
import xml.etree.ElementTree as ElementTree

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import assert_selection  # noqa: E402
import ci  # noqa: E402
import functional_shards  # noqa: E402
import guard_shards  # noqa: E402
import matrix_check  # noqa: E402
import repeat  # noqa: E402
import pin_dependencies  # noqa: E402
import run_summary  # noqa: E402
import run_warnings  # noqa: E402

sys.path.insert(0, os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "scripts"))

import same_build  # noqa: E402


def fail(message):
    print(f"  FAIL: {message}")
    return 1


def _map_at(root, task_dir, lines=3):
    """A map directory shaped like the plugin's: `<task>-<hash>/coverage.tsv`."""
    path = os.path.join(root, ".gradle", "yoriwake", task_dir)
    os.makedirs(path)
    with open(os.path.join(path, ci.MAP_FILE), "w", encoding="utf-8") as handle:
        handle.write("".join(f"dev.demo.Test{n}\tSUCCESSFUL\tdev.demo.Alpha\n" for n in range(lines)))
    return path


def case_finds_a_map_under_a_task_directory_it_could_not_predict():
    """The reason the workflow shelled out to `find`: the directory carries a hash."""
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        expected = _map_at(root, "test-1fb574ab")
        found = ci.find_map(root)
        if found != [expected]:
            problems += fail(f"expected [{expected}], got {found}")
        if ci.records(expected) != 3:
            problems += fail(f"expected 3 records, got {ci.records(expected)}")
    return problems


def case_find_map_prints_a_readable_file_because_the_workflow_greps_it():
    """The defect this case exists for shipped: the workflow grepped a directory.

    `find_map()` returns directories and the CLI prints a file, and only the second is a contract
    with anything outside this module -- `verify.yml` does `grep -q ... "$map"` on what it prints.
    Asserting the return value alone is what let the mismatch through review.
    """
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        _map_at(root, "test-1fb574ab")
        import contextlib
        import io

        captured = io.StringIO()
        with contextlib.redirect_stdout(captured):
            code = ci.main(["find-map", root])
        printed = captured.getvalue().strip()
        if code != 0:
            problems += fail(f"find-map exited {code} with a map present")
        if not os.path.isfile(printed):
            problems += fail(f"find-map printed {printed!r}, which is not a readable file; the "
                             f"workflow greps this path")
        elif os.path.basename(printed) != ci.MAP_FILE:
            problems += fail(f"find-map printed {printed!r}, not the map file")
    return problems


def case_no_map_is_reported_rather_than_returned_as_success():
    """A missing map is the state that must not read as an empty one."""
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        if ci.find_map(root) != []:
            problems += fail("a project with no .gradle/yoriwake should find nothing")
        if ci.main(["find-map", root]) == 0:
            problems += fail("find-map exited 0 with no map; the job would carry on")
    return problems


def case_the_newest_map_wins_when_a_project_has_several():
    """One directory per test task, and a stale one must not shadow the fresh one."""
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        old = _map_at(root, "test-aaaaaaaa")
        new = _map_at(root, "otherTest-bbbbbbbb")
        os.utime(old, (1, 1))
        os.utime(new, (10_000_000, 10_000_000))
        found = ci.find_map(root)
        if not found or found[0] != new:
            problems += fail(f"expected the newest map first, got {found}")
    return problems


def case_the_mutation_changes_exactly_its_line():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        source = os.path.join(root, "Alpha.java")
        with open(source, "w", encoding="utf-8") as handle:
            handle.write("int twice(int n) {\n    return n * 2;\n}\nint thrice(int n) { return n * 2; }\n")
        ci.edit(source, *ci.MUTATION)
        with open(source, encoding="utf-8") as handle:
            after = handle.read()
        if after.count("return n * 3;") != 1:
            problems += fail(f"expected one replacement, got {after.count('return n * 3;')}")
        if "int thrice(int n) { return n * 2; }" not in after:
            problems += fail("the second occurrence was changed; the mutation is not the one asserted")
    return problems


def case_a_mutation_that_would_be_silent_fails_loudly():
    """`sed` exits 0 here. That is the defect this file exists for."""
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        source = os.path.join(root, "Alpha.java")
        with open(source, "w", encoding="utf-8") as handle:
            handle.write("int twice(int n) {\n    return n + n;\n}\n")
        try:
            ci.edit(source, *ci.MUTATION)
        except SystemExit:
            pass
        else:
            problems += fail("an absent pattern was accepted; the job would assert on an unmutated tree")
    return problems


def case_restore_is_the_mutation_backwards():
    """Byte for byte, line endings included: on Windows text mode wrote CRLF into an LF checkout."""
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        source = os.path.join(root, "Alpha.java")
        original = b"int twice(int n) {\n    return n * 2;\n}\n"
        with open(source, "wb") as handle:
            handle.write(original)
        ci.main(["mutate", source])
        ci.main(["restore", source])
        with open(source, "rb") as handle:
            if handle.read() != original:
                problems += fail("restore did not return the file to its original bytes")
    return problems


def case_each_source_gets_its_own_mutation_and_restore():
    """Epsilon also has `return n * 2;`; Alpha's mutation applied to it would break the wrong test."""
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        source = os.path.join(root, "Epsilon.java")
        original = 'public int twice(int n) {\n    return n * 2;\n}\npublic String label() { return "E"; }\n'
        with open(source, "w", encoding="utf-8") as handle:
            handle.write(original)
        ci.main(["mutate", source])
        with open(source, encoding="utf-8") as handle:
            after = handle.read()
        if "public String name()" not in after or "return n * 3;" in after:
            problems += fail(f"Epsilon was not given its own mutation: {after!r}")
        ci.main(["restore", source])
        with open(source, encoding="utf-8") as handle:
            if handle.read() != original:
                problems += fail("restore did not return Epsilon to its original bytes")
    return problems


def case_a_source_without_a_mutation_is_refused():
    try:
        ci.mutation_for("samples/demo/src/main/java/dev/demo/Beta.java")
    except SystemExit:
        return 0
    return fail("a file with no defined mutation was accepted")


def _selecting_run(root, ran, failed, decisions, notes):
    """Writes what assert_selection reads: one result file and one decision record."""
    results = os.path.join(root, "samples", "demo", "build", "test-results", "test")
    os.makedirs(results)
    cases = "".join(
        f'<testcase classname="{t.rsplit(".", 1)[0]}" name="{t.rsplit(".", 1)[1]}()">'
        + ("<failure/>" if t in failed else "") + "</testcase>"
        for t in ran
    )
    with open(os.path.join(results, "TEST-run.xml"), "w", encoding="utf-8") as handle:
        handle.write(f"<testsuite>{cases}</testsuite>")
    map_dir = os.path.join(root, "samples", "demo", ".gradle", "yoriwake", "test-1fb574ab")
    os.makedirs(map_dir)
    with open(os.path.join(map_dir, "decisions.tsv"), "w", encoding="utf-8") as handle:
        handle.write("".join(f"#!{key}\t{value}\n" for key, value in notes.items()))
        handle.write("".join(f"{t}\t{verdict}\t{reason}\n" for t, (verdict, reason) in decisions.items()))


def _asserts(ran, failed, decisions, notes, mutated="epsilon"):
    """assert_selection's exit for one round over a fake run, its printing swallowed."""
    import contextlib
    import io
    with tempfile.TemporaryDirectory() as root:
        _selecting_run(root, ran, failed, decisions, notes)
        here = os.getcwd()
        os.chdir(root)
        try:
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                return assert_selection.main(["--mutated", mutated])
        finally:
            os.chdir(here)


def case_the_epsilon_round_fails_unless_the_registry_test_ran_by_its_load():
    """Each check must be able to fail: a run that never read the map also runs the broken test."""
    problems = 0
    broken = "dev.demo.EpsilonRegistryTest.everyRegisteredTypeExposesTheMethodsTheRegistryPromises"
    others = [f"dev.demo.{name}.t" for name in ("AlphaTest", "BetaTest", "GammaTest", "DeltaShapeTest")]
    narrowed = {broken: ("included", "SHARES_JVM_WITH_CHANGE"), **{t: ("excluded", "SKIPPED") for t in others}}
    notes = {"input.yoriwake.change.classes": "dev.demo.Epsilon", "outcome": "narrowed"}
    if _asserts([broken], {broken}, narrowed, notes) != 0:
        problems += fail("a correct Epsilon round was rejected")
    if _asserts([broken], {broken}, {**narrowed, broken: ("included", "NOT_IN_MAP")}, notes) == 0:
        problems += fail("the registry test included as NOT_IN_MAP passed; a map nobody read looks the same")
    skipped = {**narrowed, broken: ("excluded", "SKIPPED")}
    if _asserts([], set(), skipped, notes) == 0:
        problems += fail("a run that skipped the registry test passed the Epsilon round")
    widened = {t: ("included", "FULL_RUN") for t in [broken] + others}
    full = {**notes, "outcome": "full-run", "full-run-kind": "no-coverage-for-changed"}
    if _asserts([broken] + others, {broken}, widened, full) == 0:
        problems += fail("a run that widened to everything passed as one the load narrowed")
    return problems


def case_a_map_from_another_os_must_widen_the_run_and_say_why():
    """A map is per operating system: a run that narrowed from another OS's map must fail the job."""
    problems = 0
    broken = ["dev.demo.AlphaTest.doubles", "dev.demo.AlphaTest.doublesAgain"]
    others = [f"dev.demo.{name}.t" for name in ("BetaTest", "GammaTest")]
    widened = {t: ("included", "DAEMON_REFUSED") for t in broken + others}
    notes = {"full-run-kind": "daemon-refused", "refusal-kind": "environment-changed"}
    if _asserts(broken + others, set(broken), widened, notes, "alpha-on-another-os") != 0:
        problems += fail("a correct refusal of another operating system's map was rejected")
    narrowed = {**{t: ("included", "REACHES_CHANGE") for t in broken}, **{t: ("excluded", "SKIPPED") for t in others}}
    if _asserts(broken, set(broken), narrowed, {"outcome": "narrowed"}, "alpha-on-another-os") == 0:
        problems += fail("a run that narrowed from another operating system's map passed")
    if _asserts(broken + others, set(broken), widened, {**notes, "refusal-kind": "git-unavailable"}, "alpha-on-another-os") == 0:
        problems += fail("a run widened for another reason passed as the environment's refusal")
    return problems


def case_discard_removes_results_and_leaves_the_map_alone_by_default():
    """A selecting step reads the map the capturing step wrote; deleting it would delete the subject."""
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        results = os.path.join(root, "build", "test-results", "test")
        os.makedirs(results)
        with open(os.path.join(results, "TEST-dev.demo.AlphaTest.xml"), "w", encoding="utf-8") as handle:
            handle.write("<testsuite/>")
        map_dir = _map_at(root, "test-1fb574ab")
        decisions = [os.path.join(map_dir, name) for name in ("decisions.tsv", "decisions.tsv.42-1.part")]
        for path in decisions:
            with open(path, "w", encoding="utf-8") as handle:
                handle.write("t\tincluded\tREACHES_CHANGE\n")

        ci.discard_results(root)
        if os.path.exists(results):
            problems += fail("a previous step's results survived; the next step would assert on them")
        if any(os.path.exists(path) for path in decisions):
            problems += fail("a previous round's decisions survived; the next round could be judged by them")
        if not os.path.exists(map_dir):
            problems += fail("the map was deleted without --map; the selecting step has nothing to read")

        ci.discard_results(root, drop_map=True)
        if os.path.exists(map_dir):
            problems += fail("--map did not delete the map")
    return problems


def case_discard_on_a_clean_tree_is_not_an_error():
    """The first step of a run has nothing to discard, and that is ordinary."""
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        if ci.discard_results(root) != []:
            problems += fail("discarding nothing reported something removed")
        if ci.main(["discard", root]) != 0:
            problems += fail("discard on a clean tree exited non-zero")
    return problems


WORKFLOWS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "workflows")
USES = re.compile(r"^\s*(?:-\s*)?uses:\s*(\S+)(.*)$")
PINNED = re.compile(r"^[^@\s]+@[0-9a-f]{40}$")
VERSION_COMMENT = re.compile(r"^\s+#\s*v\d+\.\d+\.\d+\s*$")


def unpinned_uses(text):
    """Each `uses:` line not pinned to a full commit SHA with a `# vX.Y.Z` comment.

    A tag can be moved to other code without a commit here, so a tag pin changes what CI runs
    without anyone reviewing it; the comment is what tells a reader which release the SHA is. A
    workflow of this repository (`./.github/workflows/...`) runs at this commit, so needs neither.
    """
    found = []
    for number, line in enumerate(text.splitlines(), start=1):
        match = USES.match(line)
        if match and match.group(1).startswith("./.github/workflows/"):
            continue
        if match and not (PINNED.match(match.group(1)) and VERSION_COMMENT.match(match.group(2))):
            found.append(f"line {number}: {line.strip()}")
    return found


def moving_runner_labels(text):
    """Each line naming `ubuntu-latest`: the label moves to a new image without a commit here, so
    CI changes underneath every job without anyone reviewing it."""
    return [f"line {number}: {line.strip()}" for number, line in enumerate(text.splitlines(), start=1)
            if "ubuntu-latest" in line]


def unexplained_uploads(text):
    """Each `upload-artifact` step without `retention-days` in its block, or without a `#` comment
    on the line above it: an artifact nobody sized is kept 90 days, and one nobody named a reader
    for cannot be sized. A step opened by `- if:` starts there."""
    lines = text.splitlines()
    found = []
    for number, line in enumerate(lines):
        if "actions/upload-artifact@" not in line or not line.lstrip().startswith(("- uses:", "uses:")):
            continue
        start = number
        if not line.lstrip().startswith("- "):
            start = next(i for i in range(number, -1, -1) if lines[i].lstrip().startswith("- "))
        indent = len(lines[start]) - len(lines[start].lstrip())
        end = next((i for i in range(start + 1, len(lines))
                    if lines[i].strip() and len(lines[i]) - len(lines[i].lstrip()) <= indent), len(lines))
        if not any(l.strip().startswith("retention-days:") for l in lines[start:end]):
            found.append(f"line {number + 1}: no retention-days")
        if start == 0 or not lines[start - 1].strip().startswith("#"):
            found.append(f"line {number + 1}: no comment naming its reader above the step")
    return found


def case_an_upload_without_a_retention_or_a_reader_is_reported():
    problems = 0
    good = ("      # The check job reads it.\n"
            "      - uses: actions/upload-artifact@0123456789012345678901234567890123456789 # v4.0.0\n"
            "        with:\n          name: a\n          retention-days: 1\n")
    if unexplained_uploads(good):
        problems += fail(f"an upload with a comment and a retention was reported: {unexplained_uploads(good)}")
    guarded = good.replace("      - uses:", "      - if: failure()\n        uses:")
    if unexplained_uploads(guarded):
        problems += fail(f"an upload opened by `- if:` was reported: {unexplained_uploads(guarded)}")
    if not any("retention" in p for p in unexplained_uploads(good.replace("          retention-days: 1\n", ""))):
        problems += fail("an upload without retention-days passed")
    if not any("comment" in p for p in unexplained_uploads("      run: x\n" + good.split("\n", 1)[1])):
        problems += fail("an upload whose line above is code passed")
    borrowed = good.replace("          retention-days: 1\n", "") + "      - run: true\n        retention-days: 1\n"
    if not any("retention" in p for p in unexplained_uploads(borrowed)):
        problems += fail("a retention-days of the next step was counted for this one")
    return problems


# Jobs that select against a map captured on another OS: they assert that every test runs, and a
# patch release on one OS may not exist on the other, so they resolve the JDK themselves.
CROSS_OS = {
    "select-on-windows": "selects on Windows against the Linux map",
    "select-on-linux": "selects on Linux against the Windows map",
}


def _artifact_names(job, action):
    """The `name:` or `pattern:` of each `action` step in a job's text, up to the next step, a
    `${{ }}` expression read as `*`."""
    names = []
    lines = job.splitlines()
    for number, line in enumerate(lines):
        if f"actions/{action}@" not in line:
            continue
        for after in lines[number + 1:]:
            if after.lstrip().startswith("- "):
                break
            if after.strip().startswith(("name:", "pattern:")):
                names.append(re.sub(r"\$\{\{[^}]*\}\}", "*", after.split(":", 1)[1].strip()))
                break
    return names


# The one fallback allowed before a capture's output: a matrix row selecting across OSes.
CROSS_OS_ROW = re.compile(r"^\$\{\{\s*matrix\.from != matrix\.os && '21' \|\|\s*$")


def unpinned_map_jdks(text):
    """Each job that downloads a `coverage-map*` artifact and resolves its JDK on its own: a map
    selected against on another patch release runs every test. Its `java-version` must read the
    output of the job that uploaded the map, with no fallback after it."""
    jobs = release_jobs(text)
    producers = {name: job for job, body in jobs.items()
                 for name in _artifact_names(body, "upload-artifact") if name.startswith("coverage-map")}
    found = []
    for producer in sorted(set(producers.values())):
        body = jobs[producer]
        emitted = re.findall(r"^\s+jdk[\w-]*:\s*\$\{\{\s*steps\.([\w-]+)\.outputs\.", body, re.MULTILINE)
        if not emitted or not all(re.search(rf"^\s+id:\s*{re.escape(step)}\s*$", body, re.MULTILINE) for step in emitted):
            found.append(f"{producer}: uploads a map but emits no JDK output from one of its steps")
    for job, body in jobs.items():
        maps = [n for n in _artifact_names(body, "download-artifact") if n.startswith("coverage-map")]
        if not maps or job in CROSS_OS:
            continue
        versions = re.findall(r"^\s*java-version:\s*(.*)$", body, re.MULTILINE)
        for name in maps:
            producer = producers.get(name)
            reads = re.compile(rf"needs\.{re.escape(producer)}\.outputs[.\[]") if producer else None
            if not versions or not all(reads and (match := reads.search(v)) and "||" not in v[match.end():]
                                       and ("||" not in v[:match.start()] or CROSS_OS_ROW.match(v[:match.start()]))
                                       for v in versions):
                found.append(f"{job}: java-version {versions} does not read {producer or '?'}'s JDK for {name}")
    return found


def case_a_map_consumer_that_resolves_its_own_jdk_is_reported():
    problems = 0
    with open(os.path.join(WORKFLOWS, "verify.yml"), encoding="utf-8") as handle:
        verify = handle.read()
    with open(os.path.join(WORKFLOWS, "matrix.yml"), encoding="utf-8") as handle:
        matrix = handle.read()
    own = verify.replace("java-version: ${{ needs.capture.outputs.jdk }}", "java-version: '21'")
    if not any(p.startswith("select:") for p in unpinned_map_jdks(own)):
        problems += fail("verify.yml's select resolving '21' itself passed")
    if any(p.split(":")[0] in CROSS_OS for p in unpinned_map_jdks(verify)):
        problems += fail("a cross-OS job resolving its own JDK was reported")
    crossed = verify.replace("java-version: ${{ needs.capture-on-windows.outputs.jdk }}",
                             "java-version: ${{ needs.capture.outputs.jdk }}")
    if not any(p.startswith("select-on-windows-from-windows:") for p in unpinned_map_jdks(crossed)):
        problems += fail("a select job reading another capture's JDK passed")
    expression = "${{ matrix.from != matrix.os && '21' || needs.capture.outputs[format('jdk-{0}', matrix.os)] }}"
    if expression not in matrix:
        return problems + fail("matrix.yml's select no longer reads its capture's JDK as this case expects")
    if not unpinned_map_jdks(matrix.replace(expression, "'21'")):
        problems += fail("matrix.yml's select resolving '21' itself passed")
    fallback = "${{ matrix.from == matrix.os && needs.capture.outputs[format('jdk-{0}', matrix.os)] || '21' }}"
    if not unpinned_map_jdks(matrix.replace(expression, fallback)):
        problems += fail("a fallback after the capture's output passed")
    if not unpinned_map_jdks(matrix.replace("matrix.from != matrix.os && '21'", "matrix.from == matrix.os && '21'")):
        problems += fail("an inverted condition that gives the same-OS row '21' passed")
    if not unpinned_map_jdks(own.replace("name: coverage-map\n", "pattern: coverage-map*\n")):
        problems += fail("a consumer downloading the map by pattern was not checked")
    if not any(p.startswith("capture:") for p in unpinned_map_jdks(verify.replace("        id: jdk\n", "", 1))):
        problems += fail("a capture whose JDK output reads no step passed")
    return problems


def case_every_map_consumer_runs_its_capture_jdk():
    problems = 0
    for name in sorted(n for n in os.listdir(WORKFLOWS) if n.endswith((".yml", ".yaml"))):
        with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as handle:
            text = handle.read()
        if "\njobs:\n" not in text:
            continue
        for problem in unpinned_map_jdks(text):
            problems += fail(f"{name} {problem}")
    return problems


def case_every_upload_names_its_retention_and_its_reader():
    problems = 0
    for name in sorted(n for n in os.listdir(WORKFLOWS) if n.endswith((".yml", ".yaml"))):
        with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as handle:
            for problem in unexplained_uploads(handle.read()):
                problems += fail(f"{name} {problem}")
    return problems


def gradle_notice_problems(text):
    """What lets setup-gradle's out-of-date notice back, or saves a cache under a live daemon.

    The build runs on the supported floor on purpose, and only the build-capture switch drops the
    action's notice about it; with capture off, a job that writes the cache must stop its own
    daemons, which the action stopped for captured builds, or a Windows save can hit a lock.
    """
    if "gradle/actions/setup-gradle" not in text:
        return []
    problems = []
    if not re.search(r"^env:\n(?:  .*\n)*  GRADLE_ACTIONS_SKIP_BUILD_RESULT_CAPTURE: 'true'$", text, re.M):
        problems.append("no top-level env setting GRADLE_ACTIONS_SKIP_BUILD_RESULT_CAPTURE to 'true'")
    lines = text.splitlines()
    start = next(i for i, line in enumerate(lines) if line.startswith("jobs:"))
    heads = [(i, m.group(1)) for i, line in enumerate(lines)
             if i > start and (m := re.match(r"^  ([\w-]+):\s*$", line))]
    for n, (head, name) in enumerate(heads):
        job = lines[head:heads[n + 1][0] if n + 1 < len(heads) else len(lines)]
        for k, line in enumerate(job):
            if "gradle/actions/setup-gradle" not in line:
                continue
            indent = len(line) - len(line.lstrip())
            step = []
            for later in job[k + 1:]:
                if later.strip() and len(later) - len(later.lstrip()) <= indent:
                    break
                step.append(later)
            if any("cache-read-only" in s or "cache-disabled" in s for s in step):
                continue
            body = [l for l in job if l.strip() and len(l) - len(l.lstrip()) >= 4]
            if not body or body[-1].strip() != "run: ./gradlew --stop":
                problems.append(f"job {name} writes the Gradle cache and does not end by stopping the daemons")
    return problems


def case_every_workflow_keeps_the_gradle_notice_off_and_saves_no_cache_under_a_daemon():
    problems = 0
    for name in sorted(n for n in os.listdir(WORKFLOWS) if n.endswith((".yml", ".yaml"))):
        with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as handle:
            for problem in gradle_notice_problems(handle.read()):
                problems += fail(f"{name}: {problem}")
    return problems


def case_a_workflow_without_the_switch_or_a_writing_job_without_the_stop_is_reported():
    problems = 0
    head = "permissions:\n  contents: read\n\n"
    switch = "env:\n  GRADLE_ACTIONS_SKIP_BUILD_RESULT_CAPTURE: 'true'\n\n"
    setup = "      - uses: gradle/actions/setup-gradle@0123456789012345678901234567890123456789 # v6.4.0\n"
    stop = "      - name: stop\n        if: always()\n        run: ./gradlew --stop\n"
    writing = "jobs:\n  build:\n    steps:\n" + setup + "      - run: ./gradlew build\n"
    reading = ("jobs:\n  read:\n    steps:\n" + setup + "        with:\n          cache-read-only: true\n"
               "      - run: ./gradlew build\n")
    if gradle_notice_problems(head + switch + writing + stop):
        problems += fail(f"a complete workflow was reported: {gradle_notice_problems(head + switch + writing + stop)}")
    if not any("GRADLE_ACTIONS_SKIP" in p for p in gradle_notice_problems(head + writing + stop)):
        problems += fail("a workflow without the switch passed")
    if not any("job build" in p for p in gradle_notice_problems(head + switch + writing)):
        problems += fail("a cache-writing job without the stop passed")
    if gradle_notice_problems(head + switch + reading):
        problems += fail("a read-only job was required to stop its daemons")
    if gradle_notice_problems("on: push\njobs:\n  scan:\n    steps:\n      - run: true\n"):
        problems += fail("a workflow that sets no Gradle up was required to carry the switch")
    return problems


MAVEN_PINS = "maven/src/functionalTest/kotlin/io/github/zeuspizza/yoriwake/maven/FunctionalMaven.kt"


def maven_distribution_cache_problems(text):
    """Each job that runs the Maven functional suite, on its own or under the guards, without first
    restoring its distributions.

    A timed-out fetch of one distribution once failed the suite whole; kept between runs, each is
    fetched once. The cache must be keyed on the file that pins the versions, so a new one is fetched.
    """
    problems = []
    lines = text.splitlines()
    start = next((i for i, line in enumerate(lines) if line.startswith("jobs:")), len(lines))
    heads = [(i, m.group(1)) for i, line in enumerate(lines)
             if i > start and (m := re.match(r"^  ([\w-]+):\s*$", line))]
    for n, (head, name) in enumerate(heads):
        job = lines[head:heads[n + 1][0] if n + 1 < len(heads) else len(lines)]
        runs = [k for k, line in enumerate(job) if re.search(r":maven:(functionalTest|breakAttempts)\b", line)
                # The guards run the suite; listing or comparing them runs nothing.
                or ("scripts/prove_guards.py" in line
                    and not any(flag in line for flag in ("--list-selection", "--against")))]
        if not runs:
            continue
        cached = False
        for k, line in enumerate(job[:runs[0]]):
            if "actions/cache@" not in line:
                continue
            step = []
            for later in job[k + 1:runs[0]]:
                if later.lstrip().startswith("- "):
                    break
                step.append(later.strip())
            if ("path: ~/.gradle/yoriwake-maven-distributions" in step
                    and any(s.startswith("key:") and f"hashFiles('{MAVEN_PINS}')" in s for s in step)):
                cached = True
        if not cached:
            problems.append(f"job {name} runs the Maven functional suite without first restoring "
                            f"~/.gradle/yoriwake-maven-distributions keyed on {MAVEN_PINS}")
    return problems


def case_every_job_running_the_maven_suite_restores_its_distributions():
    """The release builds from fresh downloads, each checked against its SHA-512, rather than run
    binaries a cache restored, so it is left out."""
    problems = 0
    for name in sorted(n for n in os.listdir(WORKFLOWS) if n.endswith((".yml", ".yaml"))):
        if name == "release.yml":
            continue
        with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as handle:
            for problem in maven_distribution_cache_problems(handle.read()):
                problems += fail(f"{name}: {problem}")
    return problems


def case_a_maven_suite_job_without_the_distribution_cache_is_reported():
    problems = 0
    cache = ("      - uses: actions/cache@0123456789012345678901234567890123456789 # v6.1.0\n"
             "        with:\n          path: ~/.gradle/yoriwake-maven-distributions\n"
             f"          key: maven-distributions-${{{{ hashFiles('{MAVEN_PINS}') }}}}\n")
    suite = "      - run: ./gradlew build :maven:functionalTest\n"
    job = "jobs:\n  build:\n    steps:\n"
    if maven_distribution_cache_problems(job + cache + suite):
        problems += fail(f"a cached job was reported: {maven_distribution_cache_problems(job + cache + suite)}")
    if not maven_distribution_cache_problems(job + suite):
        problems += fail("a job without the cache passed")
    if not maven_distribution_cache_problems(job + suite + cache):
        problems += fail("a cache restored after the suite passed")
    if not maven_distribution_cache_problems(job + cache.replace(MAVEN_PINS, "other.kt") + suite):
        problems += fail("a cache keyed on another file passed")
    if not maven_distribution_cache_problems(job + "      - run: python3 scripts/prove_guards.py --mode fast\n"):
        problems += fail("a guard job without the cache passed")
    if maven_distribution_cache_problems(job + "      - run: python3 scripts/prove_guards.py --list-selection a.json\n"):
        problems += fail("a job that only lists the guards was required to cache")
    if maven_distribution_cache_problems(job + "      - run: python3 scripts/prove_guards.py --against base\n"):
        problems += fail("a job that only compares the guards was required to cache")
    if maven_distribution_cache_problems(job + "      - run: ./gradlew build\n"):
        problems += fail("a job that runs no Maven suite was required to cache")
    return problems


def build_cache_problems(text):
    """Each `./gradlew` line that runs the root build without `--build-cache`, and each sample build
    with it. The root build reuses compiled outputs from earlier runs; a sample build's test runs are
    what the map checks read, so none of it may come from a cache. Stopping a daemon builds nothing."""
    problems = []
    for number, line in enumerate(text.splitlines(), 1):
        if line.strip().startswith("#") or "./gradlew" not in line or "--stop" in line:
            continue
        sample = "-p samples/" in line
        if sample and "--build-cache" in line:
            problems.append(f"line {number}: a sample build uses the build cache")
        elif not sample and "--build-cache" not in line:
            problems.append(f"line {number}: a root build runs without --build-cache")
    return problems


def case_verify_reuses_compiled_outputs_but_not_the_samples():
    with open(os.path.join(WORKFLOWS, "verify.yml"), encoding="utf-8") as handle:
        return sum(fail(f"verify.yml: {problem}") for problem in build_cache_problems(handle.read()))


def case_a_build_without_the_cache_or_a_sample_with_it_is_reported():
    problems = 0
    for line in ("      - run: ./gradlew build --build-cache --console=plain\n",
                 "      - run: ./gradlew -p samples/demo test --console=plain\n",
                 "        run: ./gradlew --stop\n",
                 "# as `./gradlew build` gates locally\n"):
        if build_cache_problems(line):
            problems += fail(f"a correct line was reported: {line.strip()}")
    for line, what in (("      - run: ./gradlew build --console=plain\n", "a root build without the cache"),
                       ("      - run: ./gradlew -p samples/demo test --build-cache\n", "a sample build with it")):
        if not build_cache_problems(line):
            problems += fail(f"{what} passed")
    return problems


def maven_seed_problems(text):
    """Each job that runs the Maven functional suite, on its own or under the guards, without first
    restoring a seed of what earlier runs downloaded and handing it to the suite.

    Central once answered 404 for an artifact that exists and turned a pull request's guards red;
    a build that reads the seed asks Central only for what it lacks."""
    problems = []
    lines = text.splitlines()
    start = next((i for i, line in enumerate(lines) if line.startswith("jobs:")), len(lines))
    heads = [(i, m.group(1)) for i, line in enumerate(lines)
             if i > start and (m := re.match(r"^  ([\w-]+):\s*$", line))]
    for n, (head, name) in enumerate(heads):
        job = lines[head:heads[n + 1][0] if n + 1 < len(heads) else len(lines)]
        runs = [k for k, line in enumerate(job) if re.search(r":maven:(functionalTest|breakAttempts)\b", line)
                or ("scripts/prove_guards.py" in line
                    and not any(flag in line for flag in ("--list-selection", "--against")))]
        if not runs:
            continue
        before = job[:runs[0] + 1]
        # Unconditional: a restore under an `if:` leaves the runs it skips asking Central again.
        restored = any("actions/cache/restore@" in line and k + 2 < len(before)
                       and any("path: ~/.m2/yoriwake-seed-" in later for later in before[k + 1:k + 4])
                       and not any(later.strip().startswith("if:") for later in before[k + 1:k + 4])
                       for k, line in enumerate(before))
        if not restored:
            problems.append(f"job {name} runs the Maven functional suite without first restoring a "
                            f"seed under ~/.m2/yoriwake-seed-")
        elif not any("YORIWAKE_MAVEN_REPO_TAIL=" in line for line in before):
            problems.append(f"job {name} restores a Maven seed but does not set YORIWAKE_MAVEN_REPO_TAIL")
    return problems


def case_every_job_running_the_maven_suite_reads_a_seed():
    """The release builds from fresh downloads, so it is left out, as for the distributions."""
    problems = 0
    for name in sorted(n for n in os.listdir(WORKFLOWS) if n.endswith((".yml", ".yaml"))):
        if name == "release.yml":
            continue
        with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as handle:
            for problem in maven_seed_problems(handle.read()):
                problems += fail(f"{name}: {problem}")
    return problems


def guard_seed_problems(guards, verify):
    """Each guard job that does not restore, and hand to its suites, the seed of every Maven shard
    verify.yml runs: what only a missing shard resolves, every guard job asks of Central. The steps
    are compared as a whole, so one with a condition, or a list that is not set, does not pass."""
    suite = _job_block(verify, "maven-shard") or ""
    matrix = re.search(r"^        shard: \[([\d, ]+)\]$", suite, re.M)
    saved = re.search(r"cache/save@.*\n(?:        .*\n)*?          key: (maven-repo-v\d+)-", suite)
    if not matrix or not saved:
        return ["verify.yml's maven-shard has no matrix of shards, or saves no seed, to compare with"]
    shards = [shard.strip() for shard in matrix.group(1).split(",")]
    steps = "".join(f"      - uses: actions/cache/restore@\n        with:\n          path: ~/.m2/yoriwake-seed-{shard}\n"
                    f"          key: {saved.group(1)}-{shard}-${{{{ github.run_id }}}}\n"
                    f"          restore-keys: {saved.group(1)}-{shard}-\n" for shard in shards)
    seeds = ",".join(f"$HOME/.m2/yoriwake-seed-{shard}" for shard in shards)
    steps += f'      - run: echo "YORIWAKE_MAVEN_REPO_TAIL={seeds}" >> "$GITHUB_ENV"\n      '
    problems = []
    jobs = [name for name in re.findall(r"^  ([\w-]+):$", guards.partition("\njobs:\n")[2], re.M)
            if "YORIWAKE_MAVEN_REPO_TAIL" in _job_block(guards, name)]
    if not jobs:
        problems.append("no guard job reads a Maven seed")
    for name in jobs:
        block = re.sub(r"(?<=cache/restore@).*", "", _job_block(guards, name))
        before, found, after = block.partition(steps)
        # What follows the last step's line is the next step or a comment, not more of that step.
        if not found or not after.startswith(("- ", "#")):
            problems.append(f"job {name} does not restore the {saved.group(1)} seeds of the Maven shards {shards}, "
                            f"each on every run, and then name them all in YORIWAKE_MAVEN_REPO_TAIL")
        elif "YORIWAKE_MAVEN_REPO_TAIL" in before + after:
            problems.append(f"job {name} sets YORIWAKE_MAVEN_REPO_TAIL twice")
        elif "prove_guards.py --mode" in before:
            problems.append(f"job {name} restores the Maven seeds after its guards")
    return problems


def case_the_guard_jobs_read_the_seed_of_every_maven_shard():
    with open(os.path.join(WORKFLOWS, "guards.yml"), encoding="utf-8") as handle:
        guards = handle.read()
    with open(os.path.join(WORKFLOWS, "verify.yml"), encoding="utf-8") as handle:
        verify = handle.read()
    problems = sum(fail(f"guards.yml: {problem}") for problem in guard_seed_problems(guards, verify))
    matrix = re.search(r"^        shard: \[.*\]$", _job_block(verify, "maven-shard"), re.M).group(0)
    last = re.search(r"      - uses: actions/cache/restore@.*\n        with:\n          path: ~/\.m2/yoriwake-seed-6\n"
                     r"(?:          .*\n)*", guards).group(0)
    tail = re.search(r"      - run: echo \"YORIWAKE_MAVEN_REPO_TAIL=.*\n", guards).group(0)
    for what, edited, shards in (
            ("a seventh Maven shard", guards, verify.replace(matrix, matrix[:-1] + ", 7]")),
            ("a seed one job does not restore", guards.replace(last, "", 1), verify),
            ("a seed restored from another shard's cache",
             guards.replace(last, re.sub(r"key: maven-repo-(v\d+)-6-", r"key: maven-repo-\1-5-", last), 1), verify),
            ("a seed restored only on some runs",
             guards.replace(last, last.replace("- uses:", "- if: github.event_name == 'push'\n        uses:"), 1), verify),
            ("a seed not handed to one job's suites", guards.replace(",$HOME/.m2/yoriwake-seed-6", "", 1), verify),
            ("the seeds' list commented out", guards.replace(tail, tail.replace("- run", "# - run"), 1), verify),
            ("the seeds' list set only on some runs",
             guards.replace(tail, tail + "        if: github.event_name == 'push'\n", 1), verify),
            ("a shorter list set after the full one",
             guards.replace(tail, tail + tail.replace(",$HOME/.m2/yoriwake-seed-6", ""), 1), verify),
            ("a new version of the seeds only in verify.yml", guards,
             re.sub(r"maven-repo-v(\d+)-", r"maven-repo-v\g<1>0-", verify))):
        if (edited, shards) == (guards, verify):
            problems += fail(f"{what}: the edit changed nothing")
        elif not guard_seed_problems(edited, shards):
            problems += fail(f"{what} passed")
    return problems


def case_a_maven_suite_job_without_a_seed_is_reported():
    problems = 0
    restore = ("      - uses: actions/cache/restore@0123456789012345678901234567890123456789 # v6.1.0\n"
               "        with:\n          path: ~/.m2/yoriwake-seed-1\n          key: maven-repo-1-1\n")
    tail = "      - run: echo \"YORIWAKE_MAVEN_REPO_TAIL=$HOME/.m2/yoriwake-seed-1\" >> \"$GITHUB_ENV\"\n"
    suite = "      - run: ./gradlew :maven:functionalTest\n"
    guards = "      - run: python3 scripts/prove_guards.py --mode fast\n"
    job = "jobs:\n  build:\n    steps:\n"
    for body in (restore + tail + suite, restore + tail + guards,
                 restore + "      - run: YORIWAKE_MAVEN_REPO_TAIL=x ./gradlew :maven:functionalTest\n"):
        if maven_seed_problems(job + body):
            problems += fail(f"a seeded job was reported: {maven_seed_problems(job + body)}")
    for body, what in ((suite, "a job without the seed"), (guards, "a guard job without the seed"),
                       (suite + restore + tail, "a seed restored after the suite"),
                       (restore + suite, "a seed never handed to the suite"),
                       (restore.replace("        with:", "        if: github.event_name == 'push'\n        with:")
                        + tail + suite, "a seed restored only on some runs")):
        if not maven_seed_problems(job + body):
            problems += fail(f"{what} passed")
    for body in ("      - run: python3 scripts/prove_guards.py --list-selection a.json\n",
                 "      - run: python3 scripts/prove_guards.py --against base\n", "      - run: ./gradlew build\n"):
        if maven_seed_problems(job + body):
            problems += fail(f"{body.strip()} was required to read a seed")
    return problems


def case_a_seed_takes_what_a_build_downloaded_but_not_the_plugin_or_failures():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        source, seed = os.path.join(root, "m2"), os.path.join(root, "seed")
        files = {"org/junit/junit-bom/5.11.4/junit-bom-5.11.4.pom": "pom",
                 "org/a/b/1/b-1.jar": "jar",
                 "org/a/b/1/_remote.repositories": "central",
                 "org/a/c/1/c-1.jar.lastUpdated": "failed",
                 "org/a/c/resolver-status.properties": "failed",
                 "org/a/d/1/d-1.jar.3f2a.tmp": "half",
                 ".locks/artifact~org.a~b~1.lock": "lock",
                 "io/github/zeuspizza/yoriwake-maven-plugin/0.1.0-SNAPSHOT/p.jar": "plugin",
                 "io/github/zeuspizza/other/1/o.jar": "installed",
                 "dev/demo/lib/1.0-SNAPSHOT/lib-1.0-SNAPSHOT.jar": "fixture"}
        for path, text in files.items():
            os.makedirs(os.path.dirname(os.path.join(source, path)), exist_ok=True)
            with open(os.path.join(source, path), "w", encoding="utf-8") as handle:
                handle.write(text)
        os.makedirs(os.path.join(seed, "org/a/b/1"))
        with open(os.path.join(seed, "org/a/b/1/b-1.jar"), "w", encoding="utf-8") as handle:
            handle.write("seeded")
        added = ci.seed_maven_repo(source, seed)
        taken = sorted(os.path.relpath(os.path.join(d, n), seed).replace(os.sep, "/")
                       for d, _, names in os.walk(seed) for n in names)
        expected = ["org/a/b/1/_remote.repositories", "org/a/b/1/b-1.jar",
                    "org/junit/junit-bom/5.11.4/junit-bom-5.11.4.pom"]
        if added != 2 or taken != expected:
            problems += fail(f"the seed took {added} files and holds {taken}, not 2 and {expected}")
        with open(os.path.join(seed, "org/a/b/1/b-1.jar"), encoding="utf-8") as handle:
            if handle.read() != "seeded":
                problems += fail("a file the seed held was overwritten")
        if ci.seed_maven_repo(source, seed) != 0:
            problems += fail("a second seeding added files")
    return problems


def case_a_tag_pin_is_reported():
    problems = 0
    if not unpinned_uses("    steps:\n      - uses: actions/checkout@v7\n"):
        problems += fail("`actions/checkout@v7` passed the pin check")
    return problems


def case_a_sha_without_its_version_comment_is_reported():
    problems = 0
    line = "      - uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1\n"
    if not unpinned_uses(line):
        problems += fail("a SHA pin without a `# vX.Y.Z` comment passed the pin check")
    if unpinned_uses(line.rstrip("\n") + " # v7.0.1\n"):
        problems += fail("a SHA pin with its version comment was reported")
    return problems


def case_no_workflow_names_a_moving_linux_runner():
    problems = 0
    for text, expected in (
        ("    runs-on: ubuntu-latest\n", 1),
        ("        runner: [ubuntu-latest, windows-latest]\n", 1),
        ("    runs-on: ubuntu-24.04\n        os: windows-latest\n", 0),
    ):
        if len(moving_runner_labels(text)) != expected:
            problems += fail(f"moving_runner_labels({text!r}) should report {expected} line(s)")
    for name in sorted(name for name in os.listdir(WORKFLOWS) if name.endswith((".yml", ".yaml"))):
        with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as handle:
            for problem in moving_runner_labels(handle.read()):
                problems += fail(f"{name} {problem}")
    return problems


def case_every_workflow_pins_its_actions_by_sha():
    problems = 0
    names = sorted(name for name in os.listdir(WORKFLOWS) if name.endswith((".yml", ".yaml")))
    if not names:
        problems += fail(f"no workflows found under {WORKFLOWS}")
    for name in names:
        with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as handle:
            for problem in unpinned_uses(handle.read()):
                problems += fail(f"{name} {problem}")
    return problems


def case_the_early_access_job_is_dispatched_bounded_and_read_only():
    """Its value is an answer on each release candidate before a JDK ships; a run that hangs or
    writes is not that."""
    problems = 0
    with open(os.path.join(WORKFLOWS, "jdk-ea.yml"), encoding="utf-8") as handle:
        text = handle.read()
    for needle, why in (
        ("  workflow_dispatch:", "it cannot be dispatched on a release candidate"),
        ("permissions:\n  contents: read", "its token is not read-only"),
        ("    timeout-minutes: 30", "its job has no 30-minute bound"),
        ("release: EA", "it does not install an early-access build"),
        ("-Pyoriwake.functional.earlyAccessJdk=", "it does not name the JDK to the range test"),
        ("matrix_check.py early-access plugin/build/test-results/functionalTestGradle9",
         "it does not check its test ran"),
    ):
        if needle not in text:
            problems += fail(f"jdk-ea.yml: {why}")
    return problems


def case_the_early_access_check_passes_only_when_its_test_passed():
    """A skipped test is a green Gradle task, so the job's only proof is the case's own status."""
    problems = 0
    early = ("TestJvmRangeFunctionalTest", "test JVM on the newest early-access JDK(File)")
    for cases, expected in (
        ([early + ("passed",), ("TestJvmRangeFunctionalTest", JDK_11, "skipped")], None),
        ([early + ("skipped",)], "skipped"),
        ([early + ("failed",)], "failed"),
        ([("TestJvmRangeFunctionalTest", JDK_11, "passed")], "absent"),
    ):
        with tempfile.TemporaryDirectory() as root:
            directory = os.path.join(_cell(root, "linux/9.8.0/21", cases=cases), "functionalTest")
            found = matrix_check.early_access_problems(directory)
        if expected is None and found:
            problems += fail(f"a passed early-access case was refused: {found}")
        if expected is not None and (len(found) != 1 or f": {expected}," not in found[0]
                                     or matrix_check.EARLY_ACCESS_TEST not in found[0]):
            problems += fail(f"a {expected} early-access case was not named as {expected}: {found}")
    with tempfile.TemporaryDirectory() as root:
        found = matrix_check.early_access_problems(root)
    if len(found) != 1 or "ran no tests" not in found[0]:
        problems += fail(f"empty results were not refused as running no tests: {found}")
    return problems


def case_the_early_access_check_warns_on_a_wider_run_and_still_passes():
    """Tests run beyond the prediction are the safe direction: the release records them, the job
    stays green; a skipped case still fails whatever it printed."""
    import contextlib
    import io

    problems = 0
    marker = f"{matrix_check.EARLY_ACCESS_WIDER} dev.sample.AaNativeTest=NATIVE_LOAD"
    case = '<testcase name="test JVM on the newest early-access JDK(File)" classname="io.example.TestJvmRangeFunctionalTest">'
    for status, out, code, warnings in (
        ("passed", f"noise\n{marker}\n", 0, [marker]),
        ("passed", "noise\n", 0, []),
        ("skipped", f"{marker}\n", 1, [marker]),
    ):
        with tempfile.TemporaryDirectory() as root:
            body = case + ("<skipped/>" if status == "skipped" else "") + "</testcase>"
            with open(os.path.join(root, "TEST-io.example.TestJvmRangeFunctionalTest.xml"), "w", encoding="utf-8") as handle:
                handle.write(f'<testsuite name="x">{body}<system-out><![CDATA[{out}]]></system-out></testsuite>')
            summary = os.path.join(root, "summary.md")
            captured = io.StringIO()
            previous = os.environ.get("GITHUB_STEP_SUMMARY")
            os.environ["GITHUB_STEP_SUMMARY"] = summary
            try:
                with contextlib.redirect_stdout(captured):
                    exit_code = matrix_check.main(["early-access", root])
            finally:
                if previous is None:
                    del os.environ["GITHUB_STEP_SUMMARY"]
                else:
                    os.environ["GITHUB_STEP_SUMMARY"] = previous
            printed = [line for line in captured.getvalue().splitlines() if line.startswith("::warning::")]
            written = open(summary, encoding="utf-8").read() if os.path.isfile(summary) else ""
        if exit_code != code:
            problems += fail(f"a {status} early-access case printing {out!r} exited {exit_code}, not {code}")
        if printed != [f"::warning::{line}" for line in warnings]:
            problems += fail(f"a {status} early-access case printing {out!r} warned {printed}, not {warnings}")
        if any(line not in written for line in warnings) or (not warnings and written):
            problems += fail(f"the step summary for {out!r} reads {written!r}")
    source = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "plugin", "src", "functionalTest",
                          "kotlin", "io", "github", "zeuspizza", "yoriwake", "gradle", "TestJvmRangeFunctionalTest.kt")
    with open(source, encoding="utf-8") as handle:
        if f'"{matrix_check.EARLY_ACCESS_WIDER}"' not in handle.read():
            problems += fail(f"TestJvmRangeFunctionalTest does not print {matrix_check.EARLY_ACCESS_WIDER}")
    return problems


def matrix_dispatch_problems(text):
    """What would let a dispatch test something unchecked."""
    problems = []
    if not re.search(r"^  workflow_dispatch:\n    inputs:\n      candidate:\n", text, re.M):
        problems.append("it cannot be dispatched on a named candidate")
    if text.count("inputs.candidate") != 1 or "CANDIDATE: ${{ inputs.candidate }}\n" not in text:
        problems.append("a job reads the input itself, or a dispatch can fall back to the branch head")
    options = re.search(r"^      systems:\n(?:        .*\n)*?        required: true\n        type: choice\n        options:\n"
                        r"((?:          - .*\n)+)", text, re.M)
    if not options or re.findall(r"- (.*)", options.group(1)) != list(matrix_check.RUNS):
        problems.append("a dispatch does not choose one of the matrix's two runs")
    # By the run's name `matrix_check.py runs` tells which of the two it is.
    if f"\nrun-name: {matrix_check.RUN_TITLE}${{{{ inputs.systems }}}}\n" not in text:
        problems.append("the run's name does not say which systems it ran")
    # Every checkout but the candidate job's own, which checks out the branch to test ancestry on,
    # and the run summary's, which reads only this run's own script and workflow.
    if text.count("ref: ${{ needs.candidate.outputs.sha }}") != text.count("uses: actions/checkout@") - 2 or \
            '--candidate "$CANDIDATE"' not in text:
        problems.append("the jobs do not all test the candidate the first job checked")
    return problems


def case_the_matrix_tests_only_the_candidate_a_dispatch_names():
    with open(os.path.join(WORKFLOWS, "matrix.yml"), encoding="utf-8") as handle:
        text = handle.read()
    problems = sum(fail(f"matrix.yml: {problem}") for problem in matrix_dispatch_problems(text))
    for edited, expected in (
        (text.replace("CANDIDATE: ${{ inputs.candidate }}", "CANDIDATE: ${{ inputs.candidate || github.sha }}"),
         "fall back"),
        (text.replace("ref: ${{ needs.candidate.outputs.sha }}", "ref: ${{ inputs.candidate }}", 1), "reads the input"),
        (text.replace("ref: ${{ needs.candidate.outputs.sha }}\n", "", 1), "do not all test the candidate"),
        (text.replace("          - macos\n", ""), "one of the matrix's two runs"),
        (text.replace("run-name: supported matrix, ", "run-name: matrix, "), "which systems it ran"),
    ):
        if edited == text:
            problems += fail(f"the fixture edit for {expected!r} no longer applies to matrix.yml")
        elif not any(expected in problem for problem in matrix_dispatch_problems(edited)):
            problems += fail(f"an edited matrix.yml was not reported for {expected!r}")
    return problems


def case_only_every_guard_runs_on_a_schedule_once_a_day():
    """Long runs (the matrix, the sweep, the early-access JDK) are dispatched in each release check:
    on a schedule they cost runner hours on commits a pull request already proved. Every guard is
    the exception, once a day: a product pull request proves only the guards its change selects, and
    the daily run finds one it broke without selecting it, standing down when main has not moved."""
    problems = 0
    for name in sorted(n for n in os.listdir(WORKFLOWS) if n.endswith((".yml", ".yaml"))):
        with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as handle:
            text = handle.read()
        if not re.search(r"^  schedule:", text, re.M):
            continue
        if name != "guards.yml":
            problems += fail(f"{name} runs on a schedule")
            continue
        crons = re.findall(r"^    - cron: '([^']*)'", text, re.M)
        if len(crons) != 1 or not re.fullmatch(r"\d+ \d+ \* \* \*", crons[0]):
            problems += fail(f"guards.yml runs on a schedule other than once a day: {crons}")
        last = re.search(r"      - id: last-green\n((?:        .*\n)*)", _job_block(text, "changes") or "")
        if not last or "if: github.event_name == 'schedule'" not in last.group(1) \
                or "continue-on-error: true" not in last.group(1):
            problems += fail("guards.yml: the daily run's look-up of the last green run may stop it from running")
        if 'elif [ "$EVENT" = schedule ] && [ "$SKIP" = true ]; then' not in text:
            problems += fail("guards.yml: the daily run stands down on anything but the look-up's explicit answer")
        if "if: failure() && github.event_name == 'schedule'" not in (_job_block(text, "full") or ""):
            problems += fail("guards.yml: a red daily run does not point to the merges since the last green one")
    return problems

def code_scanning_problems(text):
    """What would put code scanning on every pull request, widen its token, or let it run unbounded
    or skip the Kotlin sources."""
    problems = []
    if not re.search(r"^  push:\n    branches: \[main\]\n", text, re.M):
        problems.append("it does not run on pushes to main")
    if not re.search(r"^  workflow_dispatch:", text, re.M):
        problems.append("it cannot be dispatched")
    if re.search(r"^  pull_request(_target)?:", text, re.M):
        problems.append("it runs on pull requests")
    if not re.search(r"^permissions:\n  contents: read\n(?!  )", text, re.M):
        problems.append("its top-level token is not read-only")
    if not re.search(r"^concurrency:\n  group: codeql-.*github\.run_id.*github\.ref.*\n  cancel-in-progress: true\n",
                     text, re.M):
        problems.append("a newer push to main does not cancel the older analysis")
    jobs = re.findall(r"^  ([\w-]+):\s*$", text.split("\njobs:\n", 1)[-1], re.M)
    for job in jobs:
        block = _job_block(text, job) or ""
        if not re.search(r"^    permissions:\n      contents: read\n      security-events: write\n(?!      )",
                         block, re.M):
            problems.append(f"job {job} does not ask for exactly contents: read and security-events: write")
        if "\n    timeout-minutes: " not in block:
            problems.append(f"job {job} has no time bound")
    for language, mode in (("java-kotlin", "manual"), ("python", "none"), ("actions", "none")):
        if not re.search(rf"^ +- language: {language}\n +build-mode: {mode}\n", text, re.M):
            problems.append(f"{language} is not analysed in {mode} build mode")
    traced = re.search(r"\./gradlew [^\n]*(?:\n {10}[^\n]*)*", text)
    if not traced or not re.search(r"-Dorg\.gradle\.jvmargs=\"[^\"\n]*-Xmx", traced.group(0)):
        problems.append("the traced compile runs under Gradle's default daemon memory")
    return problems


def case_code_scanning_runs_on_main_never_on_pull_requests():
    """A pull request already queues more jobs than the free plan's concurrent-job cap; the push to
    main that merges it is analysed instead. And Kotlin, most of the product, has no build-free
    mode."""
    with open(os.path.join(WORKFLOWS, "codeql.yml"), encoding="utf-8") as handle:
        text = handle.read()
    problems = sum(fail(f"codeql.yml: {problem}") for problem in code_scanning_problems(text))
    for edited, expected in (
        (text.replace("  workflow_dispatch:", "  pull_request:\n    branches: [main]\n  workflow_dispatch:"),
         "runs on pull requests"),
        (text.replace("permissions:\n  contents: read\n", "permissions:\n  contents: read\n  security-events: write\n", 1),
         "top-level token"),
        (re.sub(r"^    timeout-minutes: \d+\n", "", text, flags=re.M), "no time bound"),
        (text.replace("language: java-kotlin\n            build-mode: manual",
                      "language: java-kotlin\n            build-mode: none"), "java-kotlin is not analysed"),
        (text.replace("language: python\n            build-mode: none",
                      "language: python\n            build-mode: manual"), "python is not analysed"),
        (text.replace("      security-events: write\n", "      security-events: write\n      actions: write\n", 1),
         "exactly contents: read and security-events: write"),
        (text.replace("  cancel-in-progress: true\n", "", 1), "does not cancel"),
        (text.replace("  workflow_dispatch:\n", "", 1), "cannot be dispatched"),
        (text.replace("    branches: [main]\n", "    branches: [release]\n", 1), "pushes to main"),
        (re.sub(r"\n +-Dorg\.gradle\.jvmargs=[^\n]*", "", text), "default daemon memory"),
    ):
        if edited == text:
            problems += fail(f"the fixture edit for {expected!r} no longer applies to codeql.yml")
        elif not any(expected in problem for problem in code_scanning_problems(edited)):
            problems += fail(f"an edited codeql.yml was not reported for {expected!r}")
    # A source set the traced compile leaves out is missing from the analysis without any error.
    compile_line = re.search(r"\./gradlew ([^\n]*\n[^\n]*)\n", text)
    tasks = set(compile_line.group(1).split()) if compile_line else set()
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    for module in ("plugin", "agent", "core", "maven"):
        for source_set in sorted(os.listdir(os.path.join(root, module, "src"))):
            task = {"main": "classes", "test": "testClasses"}.get(source_set, source_set + "Classes")
            if task not in tasks:
                problems += fail(f"codeql.yml: the traced compile does not run {task} for {module}/src/{source_set}")
    return problems

LABELS = ["linux/8.14/21", "linux/9.8.0/21"]
ROWS = [
    ("Gradle", "8.14", ["*/8.14/*"], ["MatrixCellIdentityTest"]),
    ("Gradle", "9.8.0", ["*/9.8.0/*"], ["MatrixCellIdentityTest"]),
    ("Daemon JDK", "21", ["*/*/21"], ["MatrixCellIdentityTest"]),
    ("OS", "Linux", ["linux/*/*"], ["MatrixCellIdentityTest"]),
    ("Test JVM JDK", "11", ["*/*/*"], ["TestJvmRangeFunctionalTest.test JVM on JDK 11"]),
]
IDENTITY = "the builds run on the Gradle and daemon JDK this cell asks for(File)"
JDK_11 = "test JVM on JDK 11(File)"


def _cell(artifacts, label, sha="a" * 40, cases=None, observed=None, task="functionalTest", shard=""):
    """A cell's artifact as the workflow uploads it: `sha.txt` and one task's JUnit XML."""
    _, gradle, jdk = label.split("/")
    directory = os.path.join(artifacts, "cell-" + label.replace("/", "-") + shard)
    os.makedirs(os.path.join(directory, task))
    with open(os.path.join(directory, "sha.txt"), "w", encoding="utf-8") as handle:
        handle.write(sha + "\n")
    if cases is None:
        cases = [("MatrixCellIdentityTest", IDENTITY, "passed"), ("TestJvmRangeFunctionalTest", JDK_11, "passed")]
    by_class = {}
    for name, case, status in cases:
        by_class.setdefault(name, []).append((case, status))
    for name, entries in by_class.items():
        body = "".join(
            f'<testcase name="{case}" classname="io.example.{name}">'
            + {"passed": "", "skipped": "<skipped/>", "failed": "<failure message=\"x\"/>"}[status]
            + "</testcase>"
            for case, status in entries
        )
        out = f"yoriwake-cell {observed or f'gradle={gradle} jdk={jdk}'}" if name == "MatrixCellIdentityTest" else ""
        with open(os.path.join(directory, task, f"TEST-io.example.{name}.xml"), "w", encoding="utf-8") as handle:
            handle.write(f'<testsuite name="io.example.{name}">{body}<system-out><![CDATA[{out}]]></system-out></testsuite>')
    return directory


def _results(artifacts, labels=LABELS, rows=ROWS, allowlist=(), names=None):
    names = names or {label: ["cell-" + label.replace("/", "-")] for label in labels}
    return matrix_check.results_problems(artifacts, "a" * 40, names, rows, list(allowlist))[0]


def _expect(problems, fragment, what):
    if not any(fragment in problem for problem in problems):
        return fail(f"{what}: expected a problem naming {fragment!r}, got {problems}")
    return 0


def case_the_reference_table_and_the_matrix_cells_agree():
    """On the real files: every table row has its cells, every cell its rows."""
    labels = list(matrix_check.cell_artifacts(matrix_check.read(matrix_check.CELLS)))
    with open(matrix_check.REFERENCE, encoding="utf-8") as handle:
        rows = matrix_check.table_rows(handle.read())
    problems = 0
    for problem in matrix_check.table_problems(labels, rows):
        problems += fail(problem)
    return problems


def case_a_table_that_drifts_from_the_cells_is_reported():
    problems = 0
    problems += _expect(
        matrix_check.table_problems(LABELS, ROWS + [("Gradle", "9.9.0", ["*/9.9.0/*"], ["X"])]),
        "9.9.0", "a doc row with no cell")
    problems += _expect(
        matrix_check.table_problems(LABELS + ["linux/9.8.0/25"], ROWS),
        "Daemon JDK 25", "a cell with no row")
    problems += _expect(
        matrix_check.table_problems(LABELS, [("Gradle", "8.14", ["*/9.8.0/*"], ["X"])] + ROWS[1:]),
        "row Gradle '8.14'", "a row naming another version's cells")
    if matrix_check.table_problems(LABELS, ROWS):
        problems += fail(f"a matching table was reported: {matrix_check.table_problems(LABELS, ROWS)}")
    return problems


def case_a_malformed_row_or_axis_is_reported():
    """A row that renders but does not parse would otherwise be checked by nothing."""
    problems = 0
    text = "### Supported matrix\n| Axis | Value | Cells | Proved by |\n|---|---|---|---|\n| Engine | TestNG | all |\n"
    problems += _expect(matrix_check.table_problems(LABELS, ROWS + matrix_check.table_rows(text)),
                        "four columns", "a three-column row")
    problems += _expect(matrix_check.table_problems(LABELS, ROWS + [("Platform", "x", ["*/*/*"], ["X"])]),
                        "unknown axis", "an unknown axis")
    problems += _expect(matrix_check.table_problems(LABELS, ROWS + [("Engine", "x", ["*/*/*"], [])]),
                        "names no proving test", "a row with no proving test")
    return problems


CELLS_FILE = {
    "systems": {"linux": {"runner": "ubuntu-24.04", "shards": 2, "table": "linux"},
                "macos": {"runner": "macos-latest", "shards": 1, "table": "linux"},
                "windows": {"runner": "windows-latest", "shards": 1, "table": "windows"}},
    "cells": [{"os": name, "gradle": "9.8.0", "task": "functionalTestGradle9", "jdk": "21"}
              for name in ("linux", "macos", "windows")],
}


def _cells_file(**system):
    """`CELLS_FILE` with the Linux system's keys replaced."""
    return {**CELLS_FILE, "systems": {**CELLS_FILE["systems"], "linux": {**CELLS_FILE["systems"]["linux"], **system}}}


def case_a_cells_file_that_cannot_be_read_or_lies_about_its_os_stops_the_check():
    problems = 0
    cell = CELLS_FILE["cells"][0]
    matrix_check.matrix_cells(json.dumps(CELLS_FILE))
    for listed, what in (
        ({**CELLS_FILE, "cells": [{**cell, "half": "1"}]}, "a cell with a key nothing reads"),
        ({**CELLS_FILE, "cells": [{key: value for key, value in cell.items() if key != "task"}]}, "a cell without a task"),
        ({**CELLS_FILE, "cells": [{**cell, "jdk": 21}]}, "a JDK that is a number"),
        ({**CELLS_FILE, "cells": [{**cell, "os": "solaris"}]}, "a cell on a system nobody listed"),
        ({**CELLS_FILE, "cells": [cell, {**cell, "task": "functionalTest"}]}, "one label with two tasks"),
        (_cells_file(runner="macos-latest"), "a Linux label on a macOS runner"),
        *(({**CELLS_FILE, "systems": {**CELLS_FILE["systems"], name: {**CELLS_FILE["systems"][name], "runner": "ubuntu-24.04"}}},
           f"a {name} label on a Linux runner") for name in ("macos", "windows")),
        (_cells_file(shards=0), "no shard"),
        (_cells_file(shards="8"), "a shard count that is text"),
        (_cells_file(half=1), "a system with a key nothing reads"),
        ({"cells": []}, "no systems"),
    ):
        try:
            matrix_check.matrix_cells(json.dumps(listed))
        except SystemExit:
            continue
        problems += fail(f"{what} was accepted")
    return problems


def case_the_two_runs_together_expand_to_every_cell_shard_once():
    problems = 0
    text = matrix_check.read(matrix_check.CELLS)
    systems, cells = matrix_check.matrix_cells(text)
    runs = {run: matrix_check.expand(text, run) for run in matrix_check.RUNS}
    wanted = sorted((matrix_check.cell_label(cell), cell["task"], shard, systems[cell["os"]]["runner"])
                    for cell in cells for shard in range(1, systems[cell["os"]]["shards"] + 1))
    found = sorted((matrix_check.cell_label(job), job["task"], job["shard"], job["runner"])
                   for jobs in runs.values() for job in jobs["cells"])
    if found != wanted:
        problems += fail(f"the two runs hold {found}")
    if {job["os"] for job in runs["macos"]["cells"]} != {"macos"}:
        problems += fail("the macOS run has another system's cells")
    if sorted(unit["os"] for jobs in runs.values() for unit in jobs["units"]) != sorted(systems):
        problems += fail("the two runs do not build each system once")
    if any("macos" in json.dumps(jobs) for jobs in runs["linux-and-windows"].values()):
        problems += fail("the run of the other systems waits for a macOS machine")
    # What each run does beside its cells. Every check that touches macOS is in the macOS run.
    beside = {run: ([capture["os"] for capture in jobs["captures"]], [(select["from"], select["os"]) for select in jobs["selects"]])
              for run, jobs in runs.items()}
    if beside != {"linux-and-windows": (["linux"], [("linux", "linux")]),
                  "macos": (["linux", "macos"], [("linux", "macos"), ("macos", "linux")])}:
        problems += fail(f"the runs capture and select {beside}")
    for run, jobs in runs.items():
        if matrix_check.RUNS[run]["reference"] not in matrix_check.cell_artifacts(text, run):
            problems += fail(f"{run} is compared with a cell it does not run")
        captured = {capture["os"] for capture in jobs["captures"]}
        if not {select["from"] for select in jobs["selects"]} <= captured:
            problems += fail(f"{run} selects against a map it does not capture")
        # GitHub's limit on the jobs of one matrix.
        if len(jobs["cells"]) > 256:
            problems += fail(f"{run} has {len(jobs['cells'])} cell jobs")
        names = [name for named in matrix_check.cell_artifacts(text, run).values() for name in named]
        uploaded = [f"cell-{job['os']}-{job['gradle']}-{job['jdk']}-{job['shard']}-of-{job['shards']}" for job in jobs["cells"]]
        if names != uploaded:
            problems += fail(f"{run}'s summary looks for {names}")
    # A new test class costs each suite one table entry, in the table both Linux and macOS read.
    with open(functional_shards.TABLE, encoding="utf-8") as handle:
        table = json.load(handle)
    for cell in cells:
        system = systems[cell["os"]]
        if str(system["shards"]) not in table.get(f"plugin/{system['table']}/{cell['task']}", {}):
            problems += fail(f"{matrix_check.cell_label(cell)}: no shard table for {system['shards']} shards, so every class hashes")
    return problems


def case_a_complete_run_is_green():
    problems = 0
    with tempfile.TemporaryDirectory() as artifacts:
        for label in LABELS:
            _cell(artifacts, label)
        for problem in _results(artifacts):
            problems += fail(f"a complete run reported {problem}")
    return problems


def case_a_cell_run_in_shards_counts_as_one():
    problems = 0
    names = {"linux/9.8.0/21": ["cell-linux-9.8.0-21"],
             "linux/8.14/21": ["cell-linux-8.14-21-1-of-2", "cell-linux-8.14-21-2-of-2"]}
    identity, jdk_11 = ("MatrixCellIdentityTest", IDENTITY, "passed"), ("TestJvmRangeFunctionalTest", JDK_11, "passed")
    failed = ("TestJvmRangeFunctionalTest", JDK_11, "failed")
    for first, second, expected in (([identity], [jdk_11], None), ([identity], None, "8.14-21-2-of-2"),
                                    ([identity], [], "ran no tests"), ([identity, jdk_11], [jdk_11], "in two shards"),
                                    ([identity, jdk_11], [identity], "in two shards"),
                                    ([identity], [failed], "JDK 11 failed"),
                                    ([identity, failed], [jdk_11], "JDK 11 failed"),
                                    ([jdk_11], [("OnlyHereTest", "extra(File)", "passed")], "identity test did not pass")):
        with tempfile.TemporaryDirectory() as artifacts:
            _cell(artifacts, "linux/9.8.0/21")
            for number, cases in ((1, first), (2, second)):
                if cases is not None:
                    _cell(artifacts, "linux/8.14/21", cases=cases, shard=f"-{number}-of-2")
            found = _results(artifacts, names=names)
            if expected is None:
                problems += sum(fail(f"two complete shards reported {problem}") for problem in found)
            else:
                problems += _expect(found, expected, f"the shards {first} and {second}")
    # The shard without the identity test ran another task, so another Gradle.
    with tempfile.TemporaryDirectory() as artifacts:
        _cell(artifacts, "linux/9.8.0/21")
        _cell(artifacts, "linux/8.14/21", cases=[identity], shard="-1-of-2")
        _cell(artifacts, "linux/8.14/21", cases=[jdk_11], shard="-2-of-2", task="functionalTestGradle9")
        problems += _expect(_results(artifacts, names=names), "shards ran different functional tasks",
                            "a shard that ran another task")
    return problems


def case_a_test_class_no_shard_ran_is_reported():
    """Every cell leaves it out by the same table, so no comparison of cells sees it."""
    problems = 0
    with tempfile.TemporaryDirectory() as artifacts:
        for label in LABELS:
            _cell(artifacts, label, cases=[("MatrixCellIdentityTest", IDENTITY, "passed"),
                                           ("TestJvmRangeFunctionalTest$Nested", JDK_11, "passed")])
        names = {label: ["cell-" + label.replace("/", "-")] for label in LABELS}
        for classes, expected in ((["io.example.MatrixCellIdentityTest", "io.example.TestJvmRangeFunctionalTest"], []),
                                  (["io.example.GoneTest"], ["linux/9.8.0/21: no shard ran ['GoneTest']"])):
            found = matrix_check.results_problems(artifacts, "a" * 40, names, [], [], classes=classes)[0]
            if [problem for problem in found if "no shard ran" in problem] != expected:
                problems += fail(f"classes {classes} gave {found}")
    return problems


def case_a_cell_s_shard_runs_and_uploads_as_its_own():
    """A job that ran the whole suite, or another shard, would upload under a shard's name."""
    with open(os.path.join(WORKFLOWS, "matrix.yml"), encoding="utf-8") as handle:
        job = _job_block(handle.read(), "cell")
    problems = 0
    suite = job.split("- name: run the suite's shard\n")[-1].split("\n      - ")[0]
    for needed in ("          SHARD: ${{ matrix.cell.shard }}/${{ matrix.cell.shards }}\n",
                   "          TABLE: ${{ matrix.cell.table }}\n",
                   '-Pyoriwake.functional.shard="$SHARD" -Pyoriwake.functional.shardTable="$TABLE"'):
        if needed not in suite:
            problems += fail(f"matrix.yml's suite step lacks {needed.strip()!r}")
    if "name: cell-${{ matrix.cell.os }}-${{ matrix.cell.gradle }}-${{ matrix.cell.jdk }}" \
            "-${{ matrix.cell.shard }}-of-${{ matrix.cell.shards }}\n" not in job:
        problems += fail("matrix.yml uploads the shards of a cell under one name")
    return problems


def _matrix_runs(edit=lambda github: None):
    """Both runs of a candidate as GitHub answers, every shard and job green, changed by `edit`: what
    `matrix_check.py runs` says of them. An artifact is its name and what `write` puts in its
    directory."""
    sha = "a" * 40
    identity, jdk_11 = ("MatrixCellIdentityTest", IDENTITY, "passed"), ("TestJvmRangeFunctionalTest", JDK_11, "passed")
    github = {"runs": [1, 2], "rows": [], "classes": ["io.example.MatrixCellIdentityTest"], "run": {}, "jobs": {}, "artifacts": {}}

    def commit(directory, sha=sha):
        os.makedirs(directory)
        with open(os.path.join(directory, "sha.txt"), "w", encoding="utf-8") as handle:
            handle.write(sha + "\n")

    github["commit"], github["cell"] = commit, lambda cases, sha=sha: lambda directory: shutil.copytree(
        _cell(tempfile.mkdtemp(dir=github["root"]), "x/9.8.0/21", sha=sha, cases=cases, task="functionalTestGradle9"), directory)
    with tempfile.TemporaryDirectory() as github["root"]:
        for number, which in ((1, "linux-and-windows"), (2, "macos")):
            github["run"][number] = {"id": number, "path": matrix_check.WORKFLOW_PATH, "status": "completed", "run_attempt": 1,
                                     "event": "workflow_dispatch", "head_branch": "main", "display_title": f"supported matrix, {which}", "html_url": f"https://example.org/{number}"}
            artifacts = []
            for label, names in matrix_check.cell_artifacts(json.dumps(CELLS_FILE), which).items():
                parts = [[identity], [jdk_11]] if len(names) == 2 else [[identity, jdk_11]]
                artifacts += [(name, github["cell"](cases)) for name, cases in zip(names, parts)]
            artifacts += [(name, commit) for name in matrix_check.commit_artifacts(which)]
            github["artifacts"][number] = [
                {"name": name, "id": at, "created_at": "2026-12-29T01:00:00Z", "expired": False, "write": write}
                for at, (name, write) in enumerate(artifacts)]
            github["jobs"][number] = [{"name": name, "conclusion": "success", "html_url": "https://example.org/job"}
                                      for name in [*(name for name, _ in artifacts), matrix_check.SUMMARY_JOB]]
        edit(github)

        def api(path, key):
            number = int(re.match(r"actions/runs/(\d+)", path).group(1))
            if key == "jobs" and "filter=latest" not in path:
                raise AssertionError(f"{path} lists every attempt's jobs")
            return [github["run"][number]] if key is None else github[key][number]

        rows = [("Gradle", "9.8.0", ["*/9.8.0/*"], ["MatrixCellIdentityTest"]),
                ("Daemon JDK", "21", ["*/*/21"], ["MatrixCellIdentityTest"])] \
            + [("OS", name, [f"{os_name}/*/*"], ["MatrixCellIdentityTest"]) for name, os_name in matrix_check.OS_NAMES.items()] \
            + github["rows"]
        return matrix_check.runs_problems(github["runs"], sha, json.dumps(CELLS_FILE), rows, [], api,
                                          lambda artifact, directory: artifact["write"](directory), github["classes"])


def case_the_verdict_over_both_runs_is_red_for_anything_absent_or_not_green():
    problems = 0
    found, lines = _matrix_runs()
    if found or len(lines) != 5 or "linux-and-windows: run 1, attempt 1, 8 jobs, ok: https://example.org/1" not in lines:
        problems += fail(f"two complete runs gave {found}, {lines}")

    def drop(number, name, jobs=True):
        def edit(github):
            for kind in ("artifacts", "jobs") if jobs else ("artifacts",):
                kept = [entry for entry in github[kind][number] if entry["name"] != name]
                assert len(kept) < len(github[kind][number]), name
                github[kind][number] = kept
        return edit

    def ended(number, name, conclusion):
        """As GitHub leaves a job that failed or that no machine took: nothing uploaded."""
        def edit(github):
            drop(number, name, jobs=False)(github)
            next(job for job in github["jobs"][number] if job["name"] == name)["conclusion"] = conclusion
        return edit

    def again(number, name, older=False, **to):
        def edit(github):
            first = next(artifact for artifact in github["artifacts"][number] if artifact["name"] == name)
            github["artifacts"][number].insert(0, {**first, "id": 99, "created_at": "2026-12-29T0%d:00:00Z" % (0 if older else 2),
                                                   **({"write": to["write"](github)} if "write" in to else to)})
        return edit

    other = lambda github: lambda directory: github["commit"](directory, "b" * 40)  # noqa: E731
    failing = lambda github: github["cell"]([("TestJvmRangeFunctionalTest", JDK_11, "failed")])  # noqa: E731
    shard = "cell-linux-9.8.0-21-2-of-2"
    for what, edit, expected in (
        ("one macOS shard absent", drop(2, "cell-macos-9.8.0-21-1-of-1"), "macos/9.8.0/21: no artifact"),
        ("a job on another commit", again(1, "sha-unit-windows", write=other), "sha-unit-windows: ran bbb"),
        ("the Linux and Windows run alone", lambda github: github.update(runs=[1]), "no run of macos"),
        ("the macOS run alone", lambda github: github.update(runs=[2]), "no run of linux-and-windows"),
        ("one run named twice", lambda github: github.update(runs=[1, 1, 2]), "runs 1 and 1 are both linux-and-windows"),
        ("a select no machine took", ended(2, "sha-select-linux-on-macos", "cancelled"), "sha-select-linux-on-macos ended as cancelled"),
        ("a select of which nothing is left", drop(2, "sha-select-linux-on-macos"), "no artifact sha-select-linux-on-macos"),
        ("a failed select", ended(2, "sha-select-macos-on-linux", "failure"), "no artifact sha-select-macos-on-linux"),
        ("an absent macOS unit job", drop(2, "sha-unit-macos"), "no artifact sha-unit-macos"),
        ("a red macOS unit job", ended(2, "sha-unit-macos", "failure"), "sha-unit-macos ended as failure"),
        ("a skipped job", ended(1, "sha-select-linux-on-linux", "skipped"), "ended as skipped"),
        ("a run still going", lambda github: github["run"][2].update(status="in_progress"), "run 2 is in_progress"),
        ("another workflow's run", lambda github: github["run"][1].update(path=".github/workflows/verify.yml"), "run 1 is no run of"),
        ("a run without the choice in its name", lambda github: github["run"][1].update(display_title="supported matrix"), "run 1 is no run of"),
        ("a table row no cell proves", lambda github: github["rows"].append(
            ("Engine", "x", ["*/7.0/*"], ["MatrixCellIdentityTest"])), "*/7.0/* matches no cell"),
        ("a run of another branch", lambda github: github["run"][1].update(head_branch="feature"), "not dispatched from a release line"),
        ("a run a push started", lambda github: github["run"][2].update(event="push"), "not dispatched from a release line"),
        ("a release branch's run", lambda github: github["run"][1].update(head_branch="release/1.2"), None),
        ("a run without its summary job", lambda github: github["jobs"][1].pop(), "run 1 has no job"),
        ("a class in no shard", lambda github: github["classes"].append("io.example.GoneTest"), "no shard ran ['GoneTest']"),
        ("an expired artifact", lambda github: github["artifacts"][1][0].update(expired=True), "has expired"),
        ("a newer artifact with a failure", again(1, shard, write=failing), "JDK 11 failed"),
        ("an older artifact with a failure", again(1, shard, older=True, write=failing), None),
    ):
        found, lines = _matrix_runs(edit)
        if expected is None:
            problems += sum(fail(f"{what} gave {problem}") for problem in found)
        else:
            problems += _expect(found, expected, what)
    return problems


TABLE_TEXT = "### Supported matrix\n" + "".join(f"| {row} | `MatrixCellIdentityTest` |\n" for row in (
    "Gradle | 9.8.0 | `*/9.8.0/*`", "Daemon JDK | 21 | `*/*/21`", "OS | Linux | `linux/*/*`", "OS | macOS | `macos/*/*`",
    "OS | Windows | `windows/*/*`"))


@contextlib.contextmanager
def _matrix_files(root, cells=CELLS_FILE):
    """`matrix_check` reading a cells file, a table and a class of its own, under `root`."""
    paths = {"CELLS": ".github/matrix-cells.json", "REFERENCE": "docs/reference.md", "SKIPS": ".github/matrix-skips.txt"}
    sources = os.path.join(root, "plugin", "src", "functionalTest", "kotlin")
    for path, text in ((paths["CELLS"], json.dumps(cells)), (paths["REFERENCE"], TABLE_TEXT), (paths["SKIPS"], ""),
                       ("plugin/src/functionalTest/kotlin/A.kt", "package a\n\nclass MatrixCellIdentityTest {\n    @Test\n    fun a() {}\n}\n")):
        os.makedirs(os.path.dirname(os.path.join(root, path)), exist_ok=True)
        with open(os.path.join(root, path), "w", encoding="utf-8") as handle:
            handle.write(text)
    candidates = functional_shards.candidates
    with unittest.mock.patch.multiple(matrix_check, HERE=os.path.join(root, ".github"),
                                      **{name: os.path.join(root, path) for name, path in paths.items()}), \
            unittest.mock.patch.multiple(functional_shards, SOURCES=sources,
                                         candidates=lambda directory=sources: candidates(directory)):
        yield


def case_a_run_s_own_check_wants_its_unit_job_its_classes_and_its_reference_cell():
    """As the summary job calls it, on a macOS run alone."""
    problems, sha = 0, "a" * 40
    for what, left_out, source, expected in (
            ("a whole run", None, None, None),
            ("no unit job", "sha-unit-macos", None, "no artifact sha-unit-macos"),
            ("no select", "sha-select-linux-on-macos", None, "no artifact sha-select-linux-on-macos"),
            ("a class in no shard", None, "package a\n\nclass GoneTest {\n    @Test\n    fun a() {}\n}\n", "macos/9.8.0/21: no shard ran ['GoneTest']")):
        with tempfile.TemporaryDirectory() as root, tempfile.TemporaryDirectory() as artifacts, _matrix_files(root):
            _cell(artifacts, "macos/9.8.0/21", cases=[("MatrixCellIdentityTest", IDENTITY, "passed")], shard="-1-of-1",
                  task="functionalTestGradle9")
            for name in matrix_check.commit_artifacts("macos"):
                if name != left_out:
                    os.makedirs(os.path.join(artifacts, name))
                    with open(os.path.join(artifacts, name, "sha.txt"), "w", encoding="utf-8") as handle:
                        handle.write(sha)
            if source:
                with open(os.path.join(functional_shards.SOURCES, "B.kt"), "w", encoding="utf-8") as handle:
                    handle.write(source)
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                code = matrix_check.main(["results", artifacts, "--candidate", sha, "--systems", "macos"])
        if (code != 0) is not (expected is not None) or (expected or "") not in out.getvalue():
            problems += fail(f"{what}: exit {code}, {out.getvalue()!r}")
    return problems


def case_the_verdict_reads_the_cells_table_and_classes_of_the_candidate():
    """A clone stands at another commit than the candidate, whose lists are the ones its runs had."""
    problems = 0
    with contextlib.redirect_stderr(io.StringIO()):
        try:
            matrix_check.main(["runs", "1", "2", "--candidate", "abc"])
            problems += fail("a short candidate was accepted")
        except SystemExit as refused:
            if refused.code != 2:
                problems += fail(f"a short candidate ended as {refused.code}")
    with tempfile.TemporaryDirectory() as root:
        with _matrix_files(root):
            for command in (["init", "-q"], ["add", "-A"], ["commit", "-q", "-m", "A"]):
                subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@e", *command], cwd=root, check=True, capture_output=True)
            sha = subprocess.run(["git", "rev-parse", "HEAD"], cwd=root, check=True, capture_output=True, text=True).stdout.strip()
            for path in (matrix_check.CELLS, matrix_check.REFERENCE, matrix_check.SKIPS, os.path.join(functional_shards.SOURCES, "A.kt")):
                with open(path, "w", encoding="utf-8") as handle:
                    handle.write("changed since")
            given = []
            with unittest.mock.patch.object(matrix_check, "runs_problems", lambda *args: (given.extend(args), ([], []))[1]):
                code = matrix_check.main(["runs", "1", "2", "--candidate", sha])
    if code != 0 or given[:3] != [[1, 2], sha, json.dumps(CELLS_FILE)] or len(given[3]) != 5 or given[4] \
            or given[7] != {"a.MatrixCellIdentityTest"}:
        problems += fail(f"the verdict was asked with {given}")
    return problems


def case_the_matrix_workflow_hands_each_list_to_its_job():
    problems = 0
    with open(os.path.join(WORKFLOWS, "matrix.yml"), encoding="utf-8") as handle:
        text = handle.read()
    candidate = _job_block(text, "candidate")
    if '          SYSTEMS: ${{ inputs.systems }}\n        run: python3 .github/matrix_check.py expand "$SYSTEMS" >> "$GITHUB_OUTPUT"\n' \
            not in candidate + "\n":
        problems += fail("matrix.yml does not expand the systems the dispatch chose")
    for job, name, key in (("unit", "units", "unit"), ("cell", "cells", "cell"), ("capture", "captures", "include"),
                           ("select", "selects", "include")):
        if f"      {name}: ${{{{ steps.jobs.outputs.{name} }}}}\n" not in candidate \
                or f"        {key}: ${{{{ fromJSON(needs.candidate.outputs.{name}) }}}}\n" not in _job_block(text, job):
            problems += fail(f"matrix.yml's {job} job does not read its own list, {name}")
    if set(matrix_check.expand(json.dumps(CELLS_FILE), "macos")) != {"units", "cells", "captures", "selects"}:
        problems += fail("a list of jobs is read by no job")
    summary = _job_block(text, "summary") + "\n"
    for needed in ("    needs: [candidate, unit, cell, capture, select]\n", "          SYSTEMS: ${{ inputs.systems }}\n",
                   'matrix_check.py results results --candidate "$CANDIDATE" --systems "$SYSTEMS"\n'):
        if needed not in summary:
            problems += fail(f"matrix.yml's summary lacks {needed.strip()!r}")
    if "    needs: [candidate, capture]\n" not in _job_block(text, "select"):
        problems += fail("matrix.yml's select does not wait for its map")
    # A red or hung shard leaves what it has, in time for the run to be repeated.
    cell = _job_block(text, "cell")
    if "      - name: collect the shard's results\n        if: always()\n" not in cell \
            or not re.search(r"upload-artifact@[^\n]*\n        if: always\(\)\n", cell) or "    timeout-minutes: 60\n" not in cell:
        problems += fail("matrix.yml: a red shard leaves no results, or a hung one holds its machine")
    return problems


def case_the_verdict_s_names_are_the_workflow_s():
    with open(os.path.join(WORKFLOWS, "matrix.yml"), encoding="utf-8") as handle:
        text = handle.read()
    problems = 0
    if f"    name: {matrix_check.SUMMARY_JOB}\n" not in (_job_block(text, "summary") or ""):
        problems += fail("matrix.yml's summary job is not named as the verdict looks for it")
    uploaded = re.findall(r"^          name: (sha-[^\n]+)$", text, re.M)
    if uploaded != ["sha-unit-${{ matrix.unit.os }}", "sha-capture-${{ matrix.os }}", "sha-select-${{ matrix.from }}-on-${{ matrix.os }}"]:
        problems += fail(f"matrix.yml's jobs upload their commit as {uploaded}")
    return problems


def case_the_candidate_s_own_sources_say_which_classes_must_run():
    if subprocess.run(["git", "diff", "--quiet", "HEAD", "--", functional_shards.SOURCES]).returncode:
        return 0
    found = matrix_check.classes_at("HEAD")
    return 0 if found == functional_shards.candidates() else fail(f"the classes at HEAD are {sorted(found)}")


def case_a_cell_missing_a_test_the_reference_ran_fails_naming_it():
    with tempfile.TemporaryDirectory() as artifacts:
        _cell(artifacts, "linux/9.8.0/21", cases=[
            ("MatrixCellIdentityTest", IDENTITY, "passed"), ("TestJvmRangeFunctionalTest", JDK_11, "passed"),
            ("SelectionFunctionalTest", "a change selects(File)", "passed")])
        _cell(artifacts, "linux/8.14/21")
        return _expect(_results(artifacts), "SelectionFunctionalTest.a change selects", "a missing test")


def case_a_skip_passes_only_where_the_allowlist_names_it():
    problems = 0
    cases = [("MatrixCellIdentityTest", IDENTITY, "passed"), ("TestJvmRangeFunctionalTest", JDK_11, "passed"),
             ("DeclineFunctionalTest", "older Gradle(File)", "skipped")]
    with tempfile.TemporaryDirectory() as artifacts:
        for label in LABELS:
            _cell(artifacts, label, cases=cases)
        allowed = [("DeclineFunctionalTest.older Gradle", "*/*/*", "reason")]
        if _results(artifacts, allowlist=allowed):
            problems += fail(f"an allowlisted skip was reported: {_results(artifacts, allowlist=allowed)}")
        elsewhere = [("DeclineFunctionalTest.older Gradle", "*/9.8.0/*", "reason")]
        problems += _expect(_results(artifacts, allowlist=elsewhere), "linux/8.14/21: DeclineFunctionalTest",
                            "a skip allowlisted for other cells")
        problems += _expect(_results(artifacts), "skipped", "an unlisted skip")
    return problems


def case_a_cell_with_no_tests_fails():
    with tempfile.TemporaryDirectory() as artifacts:
        _cell(artifacts, "linux/9.8.0/21")
        _cell(artifacts, "linux/8.14/21", cases=[])
        return _expect(_results(artifacts), "linux/8.14/21: ran no tests", "a cell with zero tests")


def case_a_cell_that_ran_the_defaults_under_another_label_fails():
    """The identity test passes on the defaults; only the label comparison catches the cell."""
    with tempfile.TemporaryDirectory() as artifacts:
        _cell(artifacts, "linux/9.8.0/21")
        _cell(artifacts, "linux/9.8.0/25", observed="gradle=9.8.0 jdk=21")
        labels = ["linux/9.8.0/21", "linux/9.8.0/25"]
        return _expect(_results(artifacts, labels=labels), "linux/9.8.0/25: the builds ran on", "a mislabelled cell")


def case_a_row_whose_proving_test_ran_nowhere_fails():
    """Absent from every cell, the reference included, so the comparison cannot see it."""
    cases = [("MatrixCellIdentityTest", IDENTITY, "passed")]
    with tempfile.TemporaryDirectory() as artifacts:
        for label in LABELS:
            _cell(artifacts, label, cases=cases)
        return _expect(_results(artifacts), "row Test JVM JDK '11'", "a row whose test ran nowhere")


def case_a_row_whose_proving_test_was_skipped_fails_even_where_the_skip_is_allowed():
    """An allowlisted skip keeps the cell green, but the row the skipped test proves does not stand."""
    cases = [("MatrixCellIdentityTest", IDENTITY, "passed"), ("TestJvmRangeFunctionalTest", JDK_11, "skipped")]
    with tempfile.TemporaryDirectory() as artifacts:
        for label in LABELS:
            _cell(artifacts, label, cases=cases)
        allowed = [("TestJvmRangeFunctionalTest.test JVM on JDK 11", "*/*/*", "reason")]
        return _expect(_results(artifacts, allowlist=allowed), "did not pass", "a skipped proving test")

def case_a_failed_test_or_missing_identity_fails_the_cell():
    problems = 0
    with tempfile.TemporaryDirectory() as artifacts:
        _cell(artifacts, "linux/9.8.0/21")
        _cell(artifacts, "linux/8.14/21", cases=[
            ("MatrixCellIdentityTest", IDENTITY, "passed"), ("TestJvmRangeFunctionalTest", JDK_11, "failed")])
        problems += _expect(_results(artifacts), "linux/8.14/21: TestJvmRangeFunctionalTest.test JVM on JDK 11 failed",
                            "a failed test")
    with tempfile.TemporaryDirectory() as artifacts:
        _cell(artifacts, "linux/9.8.0/21")
        _cell(artifacts, "linux/8.14/21", cases=[("TestJvmRangeFunctionalTest", JDK_11, "passed")])
        problems += _expect(_results(artifacts), "identity test did not pass (absent)", "no identity test")
    return problems


def case_a_missing_or_wider_cell_fails():
    problems = 0
    with tempfile.TemporaryDirectory() as artifacts:
        _cell(artifacts, "linux/9.8.0/21")
        problems += _expect(_results(artifacts), "linux/8.14/21: no artifact", "a cell that uploaded nothing")
    with tempfile.TemporaryDirectory() as artifacts:
        _cell(artifacts, "linux/9.8.0/21")
        _cell(artifacts, "linux/8.14/21", cases=[
            ("MatrixCellIdentityTest", IDENTITY, "passed"), ("TestJvmRangeFunctionalTest", JDK_11, "passed"),
            ("OnlyHereTest", "extra(File)", "passed")])
        problems += _expect(_results(artifacts), "ran 1 test(s) the reference cell did not", "a test only one cell ran")
    with tempfile.TemporaryDirectory() as artifacts:
        _cell(artifacts, "linux/9.8.0/21")
        os.remove(os.path.join(_cell(artifacts, "linux/8.14/21"), "sha.txt"))
        problems += _expect(_results(artifacts), "linux/8.14/21: no sha.txt", "a cell with no sha.txt")
    return problems


def case_a_job_that_ran_another_commit_fails():
    problems = 0
    with tempfile.TemporaryDirectory() as artifacts:
        for label in LABELS:
            _cell(artifacts, label)
        os.makedirs(os.path.join(artifacts, "sha-select-linux-on-macos"))
        with open(os.path.join(artifacts, "sha-select-linux-on-macos", "sha.txt"), "w", encoding="utf-8") as handle:
            handle.write("b" * 40)
        found = matrix_check.commit_problems(artifacts, "a" * 40, ["sha-select-linux-on-macos", "sha-unit-macos"])
        problems += _expect(found, "sha-select-linux-on-macos: ran", "a cross-OS job on another sha")
        problems += _expect(found, "no artifact sha-unit-macos", "a unit job that left nothing")
    with tempfile.TemporaryDirectory() as artifacts:
        _cell(artifacts, "linux/9.8.0/21")
        _cell(artifacts, "linux/8.14/21", sha="c" * 40)
        problems += _expect(_results(artifacts), "linux/8.14/21: ran ccc", "a cell on another sha")
    return problems


def case_a_cell_with_two_tasks_results_fails():
    with tempfile.TemporaryDirectory() as artifacts:
        _cell(artifacts, "linux/9.8.0/21")
        directory = _cell(artifacts, "linux/8.14/21")
        os.makedirs(os.path.join(directory, "functionalTestGradle9"))
        return _expect(_results(artifacts), "one functional task", "results of two tasks")


def _sources(root, files):
    """Writes Kotlin sources under `root` and returns their directory."""
    for name, text in files.items():
        path = os.path.join(root, "src", name)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(text)
    return os.path.join(root, "src")


def _shard(root, index, count, classes):
    """One shard's results: a testcase per class (a nested class's name included)."""
    path = os.path.join(root, "shards", f"functional-linux-functionalTest-{index}-of-{count}")
    os.makedirs(path)
    cases = "".join(f'<testcase classname="{name}" name="t()" time="1.5"/>' for name in classes)
    with open(os.path.join(path, f"TEST-{index}.xml"), "w", encoding="utf-8") as handle:
        handle.write(f"<testsuite>{cases}</testsuite>")


SHARD_SOURCES = {
    "a/AlphaTest.kt": "package a\n\nclass AlphaTest {\n    @Test\n    fun one() {}\n}\n",
    "a/BetaTest.kt": "package a\n\nclass BetaTest {\n    @ParameterizedTest\n    fun many() {}\n}\n",
    # A base class, a fixture's source in a string, and the separately run package: no candidates.
    "a/Support.kt": "package a\n\nabstract class Support {\n    val fixture = \"\"\"\n        class Fixture {\n            @Test void x() {}\n        }\n    \"\"\"\n}\n",
    "breaking/AttemptTest.kt": "package io.github.zeuspizza.yoriwake.gradle.breaking\n\nclass AttemptTest {\n    @Test\n    fun t() {}\n}\n",
}


def case_the_source_scan_finds_the_test_classes_and_only_them():
    with tempfile.TemporaryDirectory() as root:
        found = functional_shards.candidates(_sources(root, SHARD_SOURCES))
    return 0 if found == {"a.AlphaTest", "a.BetaTest"} else fail(f"candidates were {sorted(found)}")


def case_shards_that_partition_the_suite_pass():
    with tempfile.TemporaryDirectory() as root:
        sources = _sources(root, SHARD_SOURCES)
        _shard(root, 1, 2, ["a.AlphaTest", "a.AlphaTest$Nested"])
        _shard(root, 2, 2, ["a.BetaTest"])
        problems = functional_shards.check(os.path.join(root, "shards"), 2, sources)
    return fail(f"a partition was rejected: {problems}") if problems else 0


def case_every_way_a_test_class_can_go_untested_fails():
    """Each check must be able to fail: a green shard set that skipped a class is the defect."""
    problems = 0
    scenarios = {
        "a class in no shard": ([["a.AlphaTest"], []], "a.BetaTest ran in no shard"),
        "a class in two shards": ([["a.AlphaTest", "a.BetaTest"], ["a.BetaTest"]], "ran in shards"),
        "a missing shard": ([["a.AlphaTest", "a.BetaTest"], None], "shard 2 of 2 left no results"),
        "a class the scan missed": ([["a.AlphaTest"], ["a.BetaTest", "a.Gamma"]], "the source scan missed it"),
    }
    for label, (shards, expected) in scenarios.items():
        with tempfile.TemporaryDirectory() as root:
            sources = _sources(root, SHARD_SOURCES)
            os.makedirs(os.path.join(root, "shards"))
            for index, classes in enumerate(shards, start=1):
                if classes is not None:
                    _shard(root, index, 2, classes)
            found = functional_shards.check(os.path.join(root, "shards"), 2, sources)
        if not any(expected in problem for problem in found):
            problems += fail(f"{label} passed the check: {found}")
    with tempfile.TemporaryDirectory() as root:
        os.makedirs(os.path.join(root, "shards", "functional-linux-functionalTest-1-of-1"))
        if not functional_shards.check(os.path.join(root, "shards"), 1, os.path.join(root, "none")):
            problems += fail("a check with no test classes to compare against passed")
    return problems


def case_every_sharded_suite_runs_all_its_shards():
    """The workflow's shard lists, the property's count and the check's count agree, 1..N; each
    check job runs when a shard fails, fails then, and reads its own suite's results."""
    problems = 0
    with open(os.path.join(WORKFLOWS, "verify.yml"), encoding="utf-8") as handle:
        text = handle.read()
    jobs = re.split(r"\n  (?=[\w-]+:\n)", text)
    sharded = [job for job in jobs if "-Pyoriwake.functional.shard=" in job]
    if not sharded:
        return fail("verify.yml runs no functional suite in shards")
    for job in sharded:
        name = job.split(":", 1)[0]
        listed = re.search(r"shard: \[([\d, ]+)\]", job)
        count = re.search(r"-Pyoriwake\.functional\.shard=\$\{\{ matrix\.shard \}\}/(\d+)", job)
        if not listed or not count:
            problems += fail(f"{name}: no shard list or shard count")
            continue
        n = int(count.group(1))
        if [int(x) for x in listed.group(1).split(",")] != list(range(1, n + 1)):
            problems += fail(f"{name}: shards {listed.group(1)} are not 1..{n}")
        # A check job gates on its shards; the Maven suite's also on the build job, whose name it took.
        check = next((j for j in jobs if re.search(rf"\n    needs: (\[changes, )?{re.escape(name)}(, build)?\]?\n", j)), "") + "\n"
        if check == "\n":
            problems += fail(f"{name}: no check job gates on it (needs: [changes, {name}])")
            continue
        # The suite's own call: the step before it builds what the suite needs, unsharded.
        task = re.search(r"\./gradlew :(plugin|maven):(\w+)(?=[^\n]*-Pyoriwake\.functional\.shard=)", job)
        module = task.group(1) if task else "plugin"
        flag = " --module maven" if module == "maven" else ""
        if f"--count {n}{flag}\n" not in check:
            problems += fail(f"{name}: its check does not expect {n} shards of the {module} suite")
        # The Maven suite's check took the unit job's required name, so it must still gate on that job.
        if module == "maven" and ("\n    name: unit and agent suites\n" not in check
                                  or "\n    needs: [changes, " + name + ", build]\n" not in check
                                  or not re.search(r"if: needs\.build\.result != 'success'\n\s+run: \|\n[^\n]*\n\s+exit 1\n", check)):
            problems += fail(f"{name}: its check is not the required `unit and agent suites` gating on the build job too")
        # Without the operating system the shard table is not read and every class hashes.
        os_name = "windows" if "runs-on: windows" in job else "linux"
        if f"-Pyoriwake.functional.shardTable={os_name} " not in job:
            problems += fail(f"{name}: it does not name its shard table ({os_name})")
        # Without these a failed shard skips its check, and GitHub counts a skipped required check
        # as passing.
        if not re.search(r"\n    if: always\(\)( &&[^\n]*)?\n", check):
            problems += fail(f"{name}: its check job does not run when a shard fails (if: always())")
        # The Maven check also runs when a change needed no Maven shard, and then skips this step.
        if not re.search(rf"if: (needs\.changes\.outputs\.maven != 'false' && )?needs\.{name}\.result != 'success'",
                         check) or "exit 1" not in check:
            problems += fail(f"{name}: its check job does not fail when a shard did not succeed")
        # One suite's check must read that suite's results, not another's.
        upload = re.search(r"name: (functional-\w+-(\w+)-)\$\{\{ matrix\.shard \}\}-of-(\d+)", job)
        if not task or not upload or upload.group(2) != task.group(2) or upload.group(3) != str(n):
            problems += fail(f"{name}: its artifact name does not name its task and shard count")
            continue
        if upload.group(1) != functional_shards.artifact_prefix(f"{module}/{os_name}/{task.group(2)}"):
            problems += fail(f"{name}: the shard table's script does not find its artifacts ({upload.group(1)}*)")
        if f"path: {module}/build/test-results/{task.group(2)}/*.xml" not in job:
            problems += fail(f"{name}: it does not upload {task.group(2)}'s results")
        if f"pattern: {upload.group(1)}*\n" not in check:
            problems += fail(f"{name}: its check does not download its own artifacts ({upload.group(1)}*)")
    return problems


def case_a_shard_accepts_only_its_own_classes():
    """A shard's check of itself: its classes by the table, and by hash for one with no entry."""
    problems = 0
    suite = "plugin/linux/functionalTest"
    with tempfile.TemporaryDirectory() as root:
        modules = {"plugin": (_sources(root, SHARD_SOURCES), functional_shards.SEPARATE_PACKAGE)}
        placed = {suite: {"5": {"a.AlphaTest": 1, "a.BetaTest": 2}}}
        # Beta hashes to shard 3 of 5: its CRC32, 1212344287, % 5 + 1.
        partly = {suite: {"5": {"a.AlphaTest": 1}}}
        for what, table, index, classes, expected in (
                ("its own class", placed, 1, ["a.AlphaTest"], None),
                ("its own class by hash", partly, 3, ["a.BetaTest"], None),
                ("no results", placed, 1, [], "no test results"),
                ("another shard's class alone", placed, 1, ["a.BetaTest"], "a.AlphaTest is in this shard and did not run"),
                ("another shard's class too", placed, 1, ["a.AlphaTest", "a.BetaTest"], "a.BetaTest ran and is not in this shard"),
                ("a class the sources do not declare", placed, 1, ["a.AlphaTest", "a.Unknown"], "a.Unknown ran"),
                ("a shard with no class", placed, 4, ["a.AlphaTest"], "no test class is in shard 4")):
            results = os.path.join(root, what.replace(" ", "-").replace("'", ""))
            if classes:
                _shard(results, index, 5, classes)
            with contextlib.redirect_stdout(io.StringIO()):
                found = functional_shards.ran_problems(results, suite, index, 5, table, modules)
            if (expected is None and found) or (expected and not any(expected in problem for problem in found)):
                problems += fail(f"a shard with {what} was reported as {found}")
    return problems


def case_a_shard_job_fails_when_its_check_does():
    """The step reads only the command's exit code. A class whose tests all skip has run, as in the
    unsharded suite."""
    problems = 0
    suite = "plugin/linux/functionalTest"
    before = functional_shards.TABLE, functional_shards.MODULES
    with tempfile.TemporaryDirectory() as root:
        _shard(root, 1, 2, ["a.AlphaTest"])
        results = os.path.join(root, "shards", "functional-linux-functionalTest-1-of-2")
        functional_shards.TABLE = os.path.join(root, "table.json")
        functional_shards.MODULES = {
            "plugin": (_sources(root, SHARD_SOURCES), functional_shards.SEPARATE_PACKAGE)}
        good, bad = {suite: {"2": {"a.AlphaTest": 1, "a.BetaTest": 2}}}, {suite: {"2": {"a.AlphaTest": 1, "a.BetaTest": 9}}}
        try:
            for table, shard, code in ((good, "1/2", 0), (good, "2/2", 1), (bad, "1/2", 1), (good, "0/2", 2), (good, "3/2", 2),
                                       (good, "1", 2), (good, "1/2/2", 2), (good, "", 2)):
                with open(functional_shards.TABLE, "w", encoding="utf-8") as handle:
                    json.dump(table, handle)
                with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                    try:
                        got = functional_shards.main(["ran", results, "--suite", suite, "--shard", shard])
                    except SystemExit as stopped:
                        got = stopped.code
                if got != code:
                    problems += fail(f"the check of shard {shard!r} exited {got}, not {code}, by the table {table}")
            with open(os.path.join(results, "TEST-1.xml"), "w", encoding="utf-8") as handle:
                handle.write('<testsuite><testcase classname="a.AlphaTest" name="t()" time="0"><skipped/></testcase></testsuite>')
            with contextlib.redirect_stdout(io.StringIO()):
                if functional_shards.ran_problems(results, suite, 1, 2, good):
                    problems += fail("a class whose only test was skipped counts as one that did not run")
        finally:
            functional_shards.TABLE, functional_shards.MODULES = before
    return problems


def case_the_shards_checks_cover_every_class_once():
    """Over 1..N, what each shard is held to is every class the sources declare, each in one shard."""
    problems = 0
    with open(functional_shards.TABLE, encoding="utf-8") as handle:
        table = json.load(handle)
    for suite, counts in table.items():
        classes = functional_shards.candidates(*functional_shards.MODULES[suite.split("/", 1)[0]])
        for count, placed in counts.items():
            shards = {name: functional_shards.shard_of(name, int(count), placed) for name in classes}
            if not classes or set(shards.values()) != set(range(1, int(count) + 1)):
                problems += fail(f"{suite}: its classes fill the shards {sorted(set(shards.values()))}, not 1..{count}")
    return problems


def case_no_downloaded_shard_is_every_shard_missing():
    with tempfile.TemporaryDirectory() as root:
        sources = _sources(root, SHARD_SOURCES)
        found = functional_shards.check(os.path.join(root, "absent"), 2, sources)
    expected = {"shard 1 of 2 left no results", "shard 2 of 2 left no results"}
    return 0 if expected <= set(found) else fail(f"a missing shards directory gave {found}")


def case_the_table_puts_each_class_in_one_shard_longest_first():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        _shard(root, 1, 2, ["a.AlphaTest"])
        _shard(root, 2, 2, ["a.BetaTest", "a.GammaTest", "a.GammaTest$Nested"])
        with open(os.path.join(root, "shards", "functional-linux-functionalTest-1-of-2", "TEST-1.xml"),
                  "w", encoding="utf-8") as handle:
            handle.write('<testsuite><testcase classname="a.AlphaTest" name="t()" time="9"/></testsuite>')
        path = os.path.join(root, "table.json")
        with contextlib.redirect_stdout(io.StringIO()):
            functional_shards.write_table([os.path.join(root, "shards")], "plugin/linux/functionalTest", 2, path)
        with open(path, encoding="utf-8") as handle:
            table = json.load(handle)
    shards = table.get("plugin/linux/functionalTest", {}).get("2", {})
    # The heaviest class alone; the two light ones, a nested class counted with its own, together.
    if shards != {"a.AlphaTest": 1, "a.BetaTest": 2, "a.GammaTest": 2}:
        problems += fail(f"the table was {table}")
    if functional_shards.assign({"b": 1.0, "a": 1.0}, 2) != {"a": 1, "b": 2}:
        problems += fail("equal times did not give the same table every time")
    return problems


def case_the_table_takes_the_mean_of_each_class_over_the_runs_that_have_it():
    problems = 0
    suite = "plugin/linux/functionalTest"
    with tempfile.TemporaryDirectory() as root:
        runs = []
        # The second run has no result for Beta, as when its shard was cancelled; Gone was removed.
        for run, times in (("1", {"a.AlphaTest": 2, "a.BetaTest": 8, "a.Gone": 90}), ("2", {"a.AlphaTest": 4})):
            runs.append(os.path.join(root, run))
            for artifact, factor in (("functional-linux-functionalTest-1-of-5", 1),
                                     # Another suite's results in the same run are not this one's.
                                     ("functional-linux-functionalTestGradle9-1-of-5", 100)):
                os.makedirs(os.path.join(root, run, artifact))
                with open(os.path.join(root, run, artifact, "TEST-1.xml"), "w", encoding="utf-8") as handle:
                    handle.write("<testsuite>" + "".join(
                        f'<testcase classname="{name}" name="t()" time="{seconds * factor}"/>'
                        for name, seconds in times.items()) + "</testsuite>")
        means = functional_shards.mean_times(runs, suite)
        if means != {"a.AlphaTest": 3.0, "a.BetaTest": 8.0, "a.Gone": 90.0}:
            problems += fail(f"the mean times were {means}")
        path = os.path.join(root, "table.json")
        functional_shards.write_table(runs, suite, 2, path, sources={"a.AlphaTest", "a.BetaTest"})
        with open(path, encoding="utf-8") as handle:
            table = json.load(handle)
        if table != {suite: {"2": {"a.AlphaTest": 2, "a.BetaTest": 1}}}:
            problems += fail(f"the table kept a class the sources no longer have: {table}")
    return problems


def case_the_table_reads_each_matrix_cell_of_its_system_and_task():
    suite = "plugin/windows/functionalTestGradle9"
    with tempfile.TemporaryDirectory() as root:
        for artifact, task, name, seconds in (
                ("cell-windows-9.8.0-21-1-of-2", "functionalTestGradle9", "a.AlphaTest", 2),
                ("cell-windows-9.8.0-21-2-of-2", "functionalTestGradle9", "a.BetaTest$Nested", 8),
                ("cell-windows-9.8.0-25", "functionalTestGradle9", "a.AlphaTest", 4),
                ("cell-windows-8.14-21-1-of-2", "functionalTest", "a.AlphaTest", 90),
                ("cell-linux-9.8.0-21", "functionalTestGradle9", "a.AlphaTest", 90)):
            os.makedirs(os.path.join(root, artifact, task))
            with open(os.path.join(root, artifact, task, "TEST-1.xml"), "w", encoding="utf-8") as handle:
                handle.write(f'<testsuite><testcase classname="{name}" name="t()" time="{seconds}"/></testsuite>')
        means = functional_shards.mean_times([root], suite)
        with contextlib.redirect_stderr(io.StringIO()):
            maven = functional_shards.mean_times([root], "maven/linux/functionalTestGradle9")
    if maven:
        return fail(f"a Maven suite took the Gradle cells' times: {maven}")
    return 0 if means == {"a.AlphaTest": 3.0, "a.BetaTest": 8.0} else fail(f"the matrix's Windows times were {means}")


def case_a_test_class_with_no_shard_table_entry_is_named_with_the_entry_to_add():
    problems = 0
    suite = "plugin/linux/functionalTest"
    with tempfile.TemporaryDirectory() as root:
        modules = {"plugin": (_sources(root, SHARD_SOURCES), functional_shards.SEPARATE_PACKAGE)}
        full = {suite: {"5": {"a.AlphaTest": 1, "a.BetaTest": 1}}}
        if functional_shards.unplaced(full, modules):
            problems += fail("a table with every class was reported")
        found = functional_shards.unplaced({suite: {"5": {"a.AlphaTest": 1}}}, modules)
        # Only the suite and count that lack the class are named.
        modules["maven"] = modules["plugin"]
        whole, partly = {"a.AlphaTest": 1, "a.BetaTest": 1}, {"a.AlphaTest": 1}
        maven = functional_shards.unplaced({suite: {"4": whole, "5": whole},
                                            "maven/linux/functionalTest": {"4": whole, "5": partly}}, modules)
        if len(maven) != 1 or 'to "maven/linux/functionalTest", "5"' not in maven[0]:
            problems += fail(f"a class missing from one Maven count was reported as {maven}")
        # Only the matrix runs a Windows suite, and its shards have room for a class that hashes.
        windows = functional_shards.unplaced({"plugin/windows/functionalTest": {"12": partly}}, modules)
        if windows:
            problems += fail(f"a class missing from a Windows suite was refused: {windows}")
    # The shard the build files give the name: its CRC32, 1212344287, % 5 + 1.
    if len(found) != 1 or f'add "a.BetaTest": 3 to "{suite}", "5"' not in found[0]:
        problems += fail(f"a class missing from the table was reported as {found}")
    return problems


def case_the_table_command_reports_what_no_run_measured():
    problems = 0
    before = functional_shards.TABLE, functional_shards.MODULES
    suite = "plugin/linux/functionalTest"
    with tempfile.TemporaryDirectory() as root:
        run, empty = os.path.join(root, "shards"), os.path.join(root, "empty")
        _shard(root, 1, 2, ["a.AlphaTest"])
        os.makedirs(empty)
        functional_shards.TABLE = os.path.join(root, "table.json")
        functional_shards.MODULES = {
            "plugin": (_sources(root, SHARD_SOURCES), functional_shards.SEPARATE_PACKAGE)}
        try:
            # Beta: measured by no run, with no entry; then with an estimated one, which is kept.
            for entries, code, said, placed in (
                    ({}, 1, "not measured: a.BetaTest has no shard", {"a.AlphaTest": 1}),
                    ({"a.BetaTest": 2}, 0, "not measured: a.BetaTest keeps shard 2",
                     {"a.AlphaTest": 1, "a.BetaTest": 2})):
                with open(functional_shards.TABLE, "w", encoding="utf-8") as handle:
                    json.dump({suite: {"2": entries}}, handle)
                printed = io.StringIO()
                with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(printed):
                    got = functional_shards.main(["table", run, empty, "--suite", suite, "--count", "2"])
                with open(functional_shards.TABLE, encoding="utf-8") as handle:
                    table = json.load(handle)[suite]["2"]
                if got != code or table != placed or said not in printed.getvalue():
                    problems += fail(f"table over {entries} exited {got} with {table}: {printed.getvalue()}")
                if f"{empty} has no results of plugin/linux/functionalTest" not in printed.getvalue():
                    problems += fail(f"a run with no results was not named: {printed.getvalue()}")
        finally:
            functional_shards.TABLE, functional_shards.MODULES = before
    return problems


def case_a_shard_table_change_names_the_modules_whose_entries_moved():
    problems = 0
    base = {"plugin/linux/a": {"2": {"a.A": 1}}, "maven/linux/a": {"2": {"m.M": 1}}}
    scenarios = (
        ({**base, "plugin/linux/a": {"2": {"a.A": 1, "a.B": 2}}}, {"plugin"}),
        ({**base, "maven/linux/a": {"2": {"m.M": 2}}}, {"maven"}),
        ({"plugin/linux/a": base["plugin/linux/a"]}, {"maven"}),
        (base, set()),
        ([], None),
    )
    with tempfile.TemporaryDirectory() as repo:
        def git(*args):
            return subprocess.run(["git", "-c", "user.email=t@example.com", "-c", "user.name=t", *args],
                                  cwd=repo, check=True, capture_output=True, text=True).stdout.strip()

        def committed(table):
            with open(os.path.join(repo, ci.FUNCTIONAL_SHARD_TABLE), "w", encoding="utf-8") as handle:
                json.dump(table, handle)
            git("add", "-A")
            git("commit", "-q", "--allow-empty", "-m", "table")
            return git("rev-parse", "HEAD")

        git("init", "-q")
        os.makedirs(os.path.join(repo, ".github"))
        start = committed(base)
        for table, expected in scenarios:
            found = ci.shard_table_modules(start, committed(table), repo)
            if found != expected:
                problems += fail(f"the modules of table {table} were {found}, should be {expected}")
            git("checkout", "-q", start)
    return problems


def case_every_functional_test_class_has_a_shard_table_entry():
    """A class with no entry is placed by hash whatever its time, on top of a shard already balanced
    to its share."""
    with open(functional_shards.TABLE, encoding="utf-8") as handle:
        table = json.load(handle)
    # A malformed table fails the case that names its problems, and cannot be searched here.
    if functional_shards.table_problems(table):
        return 0
    return sum(fail(problem) for problem in functional_shards.unplaced(table))


def case_a_table_the_filters_cannot_use_is_reported():
    problems = 0
    scenarios = {
        "a shard beyond the count": {"plugin/linux/functionalTest": {"2": {"a.A": 3}}},
        "shard zero": {"plugin/linux/functionalTest": {"2": {"a.A": 0}}},
        "a count with no classes": {"plugin/linux/functionalTest": {"2": {}}},
        "no count": {"plugin/linux/functionalTest": {"two": {"a.A": 1}}},
        "a suite of no module": {"bench/linux/functionalTest": {"2": {"a.A": 1}}},
    }
    for label, table in scenarios.items():
        if not functional_shards.table_problems(table):
            problems += fail(f"{label} passed")
    return problems


def case_the_committed_table_is_usable_and_names_only_suites_the_workflow_shards():
    """A table entry no shard job reads is a count or suite renamed under it: its classes would hash."""
    with open(functional_shards.TABLE, encoding="utf-8") as handle:
        table = json.load(handle)
    problems = sum(fail(f"shard table: {problem}") for problem in functional_shards.table_problems(table))
    with open(os.path.join(WORKFLOWS, "verify.yml"), encoding="utf-8") as handle:
        text = handle.read()
    sharded = set()
    for job in re.split(r"\n  (?=[\w-]+:\n)", text):
        found = re.search(r"\./gradlew :(plugin|maven):(\w+).*-Pyoriwake\.functional\.shard=\$\{\{ matrix\.shard \}\}/(\d+)"
                          r" -Pyoriwake\.functional\.shardTable=(\w+)", job)
        if found:
            sharded.add((f"{found.group(1)}/{found.group(4)}/{found.group(2)}", found.group(3)))
    systems, listed = matrix_check.matrix_cells(matrix_check.read(matrix_check.CELLS))
    cells = {(f"plugin/{systems[cell['os']]['table']}/{cell['task']}", str(systems[cell["os"]]["shards"])) for cell in listed}
    for suite, counts in table.items():
        for count in counts:
            if (suite, count) not in sharded | cells:
                problems += fail(f"shard table: {suite} at {count} shards is run by no job of verify.yml or matrix.yml")
    for suite, count in sorted(sharded - {(s, c) for s, counts in table.items() for c in counts}):
        problems += fail(f"verify.yml shards {suite} {count} ways with no table entry: every class hashes")
    return problems


def case_the_maven_source_scan_leaves_out_its_break_attempts():
    found = functional_shards.candidates(*functional_shards.MODULES["maven"])
    if not found or any(".breaking." in name for name in found) or not all(".maven." in name for name in found):
        return fail(f"the Maven candidates were {sorted(found)}")
    return 0


GUARD_SELECTION = {"mode": "full", "changed": "base", "guard": []}


def _guard_selection(root, labels):
    """What `prove_guards.py --list-selection` writes for `labels`."""
    path = os.path.join(root, "selection.json")
    with open(path, "w", encoding="utf-8") as handle:
        json.dump({**GUARD_SELECTION, "shard": None, "selected": len(labels),
                   "guards": [{"label": label, "suite": "unit"} for label in labels]}, handle)
    return path


def _guard_shard(root, index, count, guards, selected, header=None):
    """One shard's `--results` file: `guards` maps a label to its outcome, `header` overrides its
    selection fields."""
    path = os.path.join(root, "shards", f"guards-pr-{index}-of-{count}")
    os.makedirs(path, exist_ok=True)
    with open(os.path.join(path, "changed.json"), "w", encoding="utf-8") as handle:
        json.dump({**GUARD_SELECTION, "shard": f"{index}/{count}", "selected": selected,
                   "refused": None, **(header or {}),
                   "guards": [{"label": label, "suite": "unit", "outcome": outcome, "detail": None}
                              for label, outcome in guards.items()]}, handle)


def _guard_check(root, selection, count=2):
    return guard_shards.check(selection, os.path.join(root, "shards"), count, "changed.json")


def case_guard_shards_that_partition_the_selection_and_fire_pass():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        selection = _guard_selection(root, ["a", "b", "c"])
        _guard_shard(root, 1, 2, {"a": "fired", "c": "fired"}, 3)
        _guard_shard(root, 2, 2, {"b": "fired"}, 3)
        found = _guard_check(root, selection)
        if found:
            problems += fail(f"a complete partition was rejected: {found}")
    # An empty selection is what --changed gives a change no guard can see; every shard ran empty.
    with tempfile.TemporaryDirectory() as root:
        selection = _guard_selection(root, [])
        _guard_shard(root, 1, 2, {}, 0)
        _guard_shard(root, 2, 2, {}, 0)
        found = _guard_check(root, selection)
        if found:
            problems += fail(f"an empty selection that every shard ran was rejected: {found}")
    # A narrowed pull request whose change selects no guard runs no shard and downloads nothing.
    with tempfile.TemporaryDirectory() as root:
        found = _guard_check(root, _guard_selection(root, []), count=0)
        if found:
            problems += fail(f"an empty selection with no shard at all was rejected: {found}")
        # The same zero count with a selection is no pass: the guards ran nowhere.
        found = _guard_check(root, _guard_selection(root, ["a"]), count=0)
        if not any("a ran in no shard" in problem for problem in found):
            problems += fail(f"a selection with no shard passed: {found}")
    return problems


def case_a_dispatch_runs_only_its_named_shards_while_nothing_deciding_the_others_changed():
    """A red shard of a release check costs that shard again, not every one, unless what changed
    since could change another shard's verdict."""
    problems = 0
    every = list(range(1, 9))
    for changed, holders, expected in (
        (["docs/plans/x.md", "README.md", ""], set(), [3, 6]),
        ([], set(), [3, 6]),
        (["docs/contract.md"], set(), every),
        (["llms.txt"], set(), every),
        (["samples/demo-maven/README.md"], set(), every),
        (["scripts/prove_guards.py"], set(), every),
        (["scripts/guard_costs.json"], set(), every),
        (["plugin/src/main/kotlin/A.kt", "README.md"], set(), every),
        (["plugin/src/functionalTest/kotlin/AFunctionalTest.kt"], set(), every),
        ([".github/ci.py"], set(), every),
        # The `ci` suite's guards check the workflows: their shards run again, the others stand.
        ([".github/workflows/verify.yml"], {1, 4}, [1, 3, 4, 6]),
        ([".github/workflows/verify.yml"], {3}, [3, 6]),
        # Its cases read the README and SECURITY.md.
        (["README.md"], {1, 4}, [1, 3, 4, 6]),
        (["SECURITY.md"], {1, 4}, [1, 3, 4, 6]),
    ):
        got = ci.shards_to_run([3, 6], 8, {i: changed for i in every if i not in (3, 6)}, holders)
        if got[0] != expected or (got[1] is None) != (expected != every):
            problems += fail(f"{changed} with ci guards in {holders}: {got}, not {expected}")
    for named in ([], [9], [0, 3]):
        if ci.shards_to_run(named, 8, {}, set())[0] != every:
            problems += fail(f"shards {named} did not run every shard")
    if ci.parse_shards("3, 6") != [3, 6] or ci.parse_shards("3;6") or ci.parse_shards(""):
        problems += fail("the shards input is not read as a comma-separated list of numbers")
    return problems


# The commits an earlier dispatch and the run before it proved their shards at.
EARLIER_HEAD, OLDER_HEAD = "a" * 40, "9" * 40


def _earlier_shards(root, count=8, outcome="fired", sources=None, joined=False, header=None):
    """An earlier dispatch's downloaded shard artifacts, each with one guard of `outcome`;
    `sources` gives a shard its own run and commit, under `guards-joined` when `joined`."""
    for index in range(1, count + 1):
        name = f"guards-every-{index}-of-{count}"
        path = os.path.join(root, "earlier", "guards-joined", name) if joined else os.path.join(root, "earlier", name)
        os.makedirs(path)
        with open(os.path.join(path, "full.json"), "w", encoding="utf-8") as handle:
            json.dump({"mode": "full", "changed": None, "guard": [], "shard": f"{index}/{count}",
                       "refused": None, **(header or {}),
                       "guards": [{"label": f"g{index}", "outcome": outcome}]}, handle)
        if sources and index in sources:
            with open(os.path.join(path, "source.json"), "w", encoding="utf-8") as handle:
                json.dump(sources[index], handle)


def _reuse(root, event="workflow_dispatch", changed=None):
    """`reuse_shards` over `root`'s earlier shards, run 100 at `EARLIER_HEAD`, naming shards 3 and 6;
    `changed` maps a commit to the paths changed since."""
    diffs = changed or {}
    return ci.reuse_shards(os.path.join(root, "earlier"), os.path.join(root, "reused"), "100", EARLIER_HEAD,
                           event, ci.GUARDS_WORKFLOW, [3, 6], 8,
                           diff=lambda since: diffs.get(since, []), ci_holders=lambda count: set())


def case_an_earlier_run_stands_in_only_for_shards_it_proved_at_a_commit_still_alike():
    problems = 0
    every = list(range(1, 9))
    with tempfile.TemporaryDirectory() as root:
        _earlier_shards(root)
        os.makedirs(os.path.join(root, "reused"))
        shards, why = _reuse(root)
        kept = sorted(os.listdir(os.path.join(root, "reused")))
        if shards != [3, 6] or why or kept != [f"guards-every-{i}-of-8" for i in every if i not in (3, 6)]:
            problems += fail(f"a clean earlier run: shards {shards} ({why}), kept {kept}")
        with open(os.path.join(root, "reused", "guards-every-1-of-8", "source.json"), encoding="utf-8") as handle:
            if json.load(handle) != {"run": 100, "head": EARLIER_HEAD}:
                problems += fail("a kept shard does not name the run and commit it was proved at")
    for why, setup, event in (
        ("another shard count", lambda root: _earlier_shards(root, count=6), "workflow_dispatch"),
        ("a guard that did not fire", lambda root: _earlier_shards(root, outcome="nothing caught"), "workflow_dispatch"),
        ("a pull request's run", _earlier_shards, "pull_request"),
        ("no artifacts", lambda root: os.makedirs(os.path.join(root, "earlier")), "workflow_dispatch"),
        ("a shard of a changed-guards run", lambda root: _earlier_shards(root, header={"changed": "base"}),
         "workflow_dispatch"),
        ("a refused shard", lambda root: _earlier_shards(root, header={"refused": "dirty tree"}), "workflow_dispatch"),
        ("a shard that names another run",
         lambda root: _earlier_shards(root, sources={1: {"run": 7, "head": "7" * 40}}), "workflow_dispatch"),
        ("a shard whose commit is no commit",
         lambda root: _earlier_shards(root, sources={1: {"run": 90, "head": "--output=x"}}, joined=True),
         "workflow_dispatch"),
    ):
        with tempfile.TemporaryDirectory() as root:
            setup(root)
            os.makedirs(os.path.join(root, "reused"))
            shards, reason = _reuse(root, event)
            if shards != every or not reason or os.listdir(os.path.join(root, "reused")):
                problems += fail(f"{why}: shards {shards} ({reason}) kept {os.listdir(os.path.join(root, 'reused'))}")
    # A run that itself kept shards from an earlier one: each shard is compared from its own commit.
    with tempfile.TemporaryDirectory() as root:
        older = {1: {"run": 90, "head": OLDER_HEAD}}
        _earlier_shards(root, sources={**older, **{i: {"run": 100, "head": EARLIER_HEAD} for i in range(2, 9)}}, joined=True)
        os.makedirs(os.path.join(root, "reused"))
        shards, reason = _reuse(root, changed={OLDER_HEAD: ["scripts/prove_guards.py"]})
        if shards != every or "shard 1" not in (reason or ""):
            problems += fail(f"a change since the older run's shard was not seen: {shards} ({reason})")
    with tempfile.TemporaryDirectory() as root:
        _earlier_shards(root, sources={1: {"run": 90, "head": OLDER_HEAD}}, joined=True)
        os.makedirs(os.path.join(root, "reused"))
        shards, reason = _reuse(root, changed={OLDER_HEAD: ["README.md"]})
        with open(os.path.join(root, "reused", "guards-every-1-of-8", "source.json"), encoding="utf-8") as handle:
            kept = json.load(handle)
        if shards != [3, 6] or kept != {"run": 90, "head": OLDER_HEAD}:
            problems += fail(f"a shard kept twice lost its own run: {shards} ({reason}), {kept}")
    return problems


def case_only_the_job_that_reads_another_run_reads_actions_and_every_shard_names_its_run():
    problems = 0
    with open(os.path.join(WORKFLOWS, "guards.yml"), encoding="utf-8") as handle:
        text = handle.read()
    holders = [job for job in ("changes", "fast-shard", "fast", "full-shard", "full", "run-summary")
               if "\n      actions: read\n" in (_job_block(text, job) or "")]
    if holders != ["changes"] or text.count("\n      actions: read\n") != 1 or "\n  actions: read\n" in text:
        problems += fail(f"`actions: read` is on {holders}, not on the job that reads another run alone")
    full_shard, full = _job_block(text, "full-shard") or "", _job_block(text, "full") or ""
    if "results/source.json" not in full_shard:
        problems += fail("an every-guard shard does not record the run and commit its guards ran at")
    if full_shard.count("retention-days: 7") != 2 or "retention-days: 1" in full_shard:
        problems += fail("an every-guard shard's results are not kept a week for a later dispatch")
    if "if: always() && needs.changes.outputs.reused == 'true'\n        with:\n          name: guards-reused" not in full:
        problems += fail("the every-guard check does not join the kept shards only when there are some")
    if "name: guards-joined" not in full:
        problems += fail("the every-guard check does not keep the joined shards")
    if not re.search(r"\n          SHARDS: \$\{\{ inputs\.shards \}\}\n          REUSE: \$\{\{ inputs\.reuse \}\}", text):
        problems += fail("the dispatch inputs do not reach the script through the environment")
    return problems


def case_every_way_a_selected_guard_can_go_unproved_fails():
    """Each check must be able to fail: green shards that left a guard unproved are the defect."""
    problems = 0
    scenarios = {
        "a guard in no shard": ([{"a": "fired"}, {}], {}, "b ran in no shard"),
        "a guard in two shards": ([{"a": "fired", "b": "fired"}, {"b": "fired"}], {}, "b ran in shards [1, 2]"),
        "a missing shard": ([{"a": "fired", "b": "fired"}, None], {}, "shard 2 of 2 left no result"),
        "a guard that did not fire": ([{"a": "fired"}, {"b": "nothing caught"}], {}, "b did not fire in shard 2: nothing caught"),
        "a guard not in the selection": ([{"a": "fired", "z": "fired"}, {"b": "fired"}], {}, "z ran but is not in the selection"),
        "a shard on another base": ([{"a": "fired"}, {"b": "fired"}], {"changed": "other"}, "selected by changed='other'"),
        "a refused shard": ([{"a": "fired"}, {"b": "not proved"}], {"refused": "anchors moved"}, "shard 2 of 2 refused: anchors moved"),
        "a shard in another mode": ([{"a": "fired"}, {"b": "fired"}], {"mode": "fast"}, "selected by mode='fast'"),
        "a shard with other --guard labels": ([{"a": "fired"}, {"b": "fired"}], {"guard": ["b"]}, "selected by guard=['b']"),
        "a shard that selected another count": ([{"a": "fired"}, {"b": "fired"}], {"selected": 5}, "selected by selected=5"),
        "a result from another shard": ([{"a": "fired"}, {"b": "fired"}], {"shard": "1/2"}, "shard 2 of 2 says it is shard 1/2"),
    }
    for label, (shards, header, expected) in scenarios.items():
        with tempfile.TemporaryDirectory() as root:
            selection = _guard_selection(root, ["a", "b"])
            os.makedirs(os.path.join(root, "shards"))
            for index, guards in enumerate(shards, start=1):
                if guards is not None:
                    _guard_shard(root, index, 2, guards, 2, header if index == 2 else None)
            found = _guard_check(root, selection)
        if not any(expected in problem for problem in found):
            problems += fail(f"{label} passed the check: {found}")
    with tempfile.TemporaryDirectory() as root:
        found = _guard_check(root, _guard_selection(root, ["a"]))
    if not {"shard 1 of 2 left no result", "shard 2 of 2 left no result"} <= set(found):
        problems += fail(f"no downloaded shard at all gave {found}")
    with tempfile.TemporaryDirectory() as root:
        selection = _guard_selection(root, ["a"])
        _guard_shard(root, 1, 4, {"a": "fired"}, 1)
        found = _guard_check(root, selection)
    if not any("guards-pr-1-of-4 is a shard of 4, not of 2" in problem for problem in found):
        problems += fail(f"a shard of another count passed the check: {found}")
    return problems


GUARD_SHARD_UPLOADS = {"fast-shard": "guards-pr-", "full-shard": "guards-every-"}


def retried_upload_problems(text):
    """Each guard shard job whose results upload a GitHub error could lose: its first upload must
    not fail the job, a second, identical one must run only when the first failed and fail the job
    then."""
    problems = []
    for job, prefix in GUARD_SHARD_UPLOADS.items():
        block = _job_block(text, job)
        if block is None:
            problems.append(f"{job}: the job is gone")
            continue
        # Comment lines aside, so that a comment naming a setting cannot stand in for it.
        steps = ["\n".join(line for line in step.splitlines() if not line.lstrip().startswith("#"))
                 for step in block.split("\n      - ")]
        uploads = [step for step in steps if "upload-artifact@" in step and f"name: {prefix}" in step]
        if len(uploads) != 2:
            problems.append(f"{job}: {len(uploads)} uploads of its results, not a first and a retry")
            continue
        first, retry = uploads
        step_id = re.search(r"^(?:- )?id: (\S+)$", first.strip(), re.M)
        if step_id is None or "continue-on-error: true" not in first or "if: always()" not in first:
            problems.append(f"{job}: the first upload has no id, fails the job, or skips a failed run")
        elif f"if: always() && steps.{step_id.group(1)}.outcome == 'failure'" not in retry:
            problems.append(f"{job}: the retry does not run when, and only when, the first upload failed")
        elif "continue-on-error" in retry:
            problems.append(f"{job}: a failed retry does not fail the job")
        else:
            # The `with:` settings and the action, `overwrite` aside: the retry may replace what a
            # failed first upload left half made.
            def settings(step):
                return sorted(line.strip() for line in step.splitlines()
                              if line.startswith("          ") and "overwrite:" not in line
                              or "uses:" in line)
            if settings(first) != settings(retry):
                problems.append(f"{job}: the retry does not upload what the first one does")
    return problems


def case_every_guard_shard_retries_its_results_upload():
    with open(os.path.join(WORKFLOWS, "guards.yml"), encoding="utf-8") as handle:
        text = handle.read()
    problems = sum(fail(f"guards.yml {problem}") for problem in retried_upload_problems(text))
    mutants = {
        "no retry": lambda t: re.sub(r"\n      # The same upload, when the first failed.*?overwrite: true\n",
                                     "\n", t, flags=re.S),
        "a failing first upload": lambda t: t.replace("        continue-on-error: true\n        with:\n"
                                                       "          name: guards-", "        with:\n"
                                                       "          name: guards-"),
        "a retry on every run": lambda t: t.replace("if: always() && steps.upload.outcome == 'failure'",
                                                    "if: always()"),
        "a retry that cannot fail the job": lambda t: t.replace(
            "        if: always() && steps.upload.outcome == 'failure'\n",
            "        if: always() && steps.upload.outcome == 'failure'\n        continue-on-error: true\n"),
        "a retry of other files": lambda t: t.replace("          overwrite: true\n",
                                                      "          overwrite: true\n          compression-level: 0\n"),
        "a retry with another action": lambda t: t.replace(
            "      - uses: actions/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9 # v7.0.2\n"
            "        if: always() && steps.upload",
            "      - uses: actions/upload-artifact@0123456789012345678901234567890123456789 # v4.0.0\n"
            "        if: always() && steps.upload"),
    }
    for why, edit in mutants.items():
        edited = edit(text)
        if edited == text:
            problems += fail(f"the fixture edit for {why!r} no longer applies to guards.yml")
        elif len(retried_upload_problems(edited)) != len(GUARD_SHARD_UPLOADS):
            problems += fail(f"guards.yml with {why} was not reported for each shard job: "
                             f"{retried_upload_problems(edited)}")
    return problems


def case_every_guard_job_runs_all_its_shards_under_its_required_name():
    """Each guard job's shards are 1..N, its check expects N, runs when a shard fails and fails
    then, and reads its own shards' results; the required names sit on the check jobs alone."""
    problems = 0
    with open(os.path.join(WORKFLOWS, "guards.yml"), encoding="utf-8") as handle:
        text = handle.read()
    jobs = re.split(r"\n  (?=[\w-]+:\n)", text)
    for check_name, shard_job in (("fast", "fast-shard"), ("full", "full-shard")):
        job = next((j for j in jobs if j.startswith(f"{shard_job}:\n")), None)
        check = next((j for j in jobs if j.startswith(f"{check_name}:\n")), None)
        if job is None or check is None:
            problems += fail(f"guards.yml has no {shard_job} job and {check_name} check")
            continue
        if shard_job == "fast-shard":
            problems += fast_shard_count_problems(jobs, job, check)
        else:
            problems += every_guard_shard_count_problems(jobs, check_name, shard_job, job, check)
        # Without these a failed shard skips its check, and GitHub counts a skipped required check
        # as passing.
        if f"    needs: [changes, {shard_job}]\n" not in check:
            problems += fail(f"{check_name}: it does not wait for {shard_job}")
        if not re.search(r"\n    if: always\(\)( &&[^\n]*)?\n", check):
            problems += fail(f"{check_name}: it does not run when a shard fails (if: always())")
        if f"if: needs.{shard_job}.result != 'success'" not in check or "exit 1" not in check:
            problems += fail(f"{check_name}: it does not fail when a shard did not succeed")
    for name in ("guards, fast and the change's own", "guards, every one"):
        holders = [j.split(":", 1)[0] for j in jobs if f"    name: {name}\n" in j]
        if len(holders) != 1 or holders[0] not in ("fast", "full"):
            problems += fail(f"the required check `{name}` is on {holders}, not on one check job")
    return problems


def fast_shard_count_problems(jobs, job, check):
    """A pull request's shards come from the changes job: 1..24 with fast mode, or as many as its own
    guards need when narrowed. Fast mode always splits by 24; the change's own guards, the check
    and the artifact names by the same count."""
    problems = 0
    changes = next((j for j in jobs if j.startswith("changes:\n")), "")
    if "shard: ${{ fromJSON(needs.changes.outputs.fast_shards) }}" not in job:
        problems += fail("fast-shard: its shards are not the changes job's list")
    if "fast_shards: ${{ steps.narrow.outputs.shards || '[1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24]' }}" not in changes \
            or "fast_count: ${{ steps.narrow.outputs.count || '24' }}" not in changes:
        problems += fail("guards.yml's changes job does not default to every one of 24 shards")
    if "python3 scripts/guard_costs.py shards changed.json" not in changes:
        problems += fail("guards.yml's changes job does not size a narrowed run's shards from their cost")
    if "--mode fast --shard ${{ matrix.shard }}/24 " not in job:
        problems += fail("fast-shard: fast mode is not split by 24")
    if "COUNT: ${{ needs.changes.outputs.fast_count }}" not in job or '--shard ${{ matrix.shard }}/"$COUNT"' not in job:
        problems += fail("fast-shard: the change's own guards are not split by the changes job's count")
    if "check fast.json shards --count 24 --file fast.json" not in check \
            or 'check changed.json shards --count "$COUNT" --file changed.json' not in check \
            or "COUNT: ${{ needs.changes.outputs.fast_count }}" not in check:
        problems += fail("fast: its checks do not expect the shards each results file was split by")
    if "name: guards-pr-${{ matrix.shard }}-of-${{ needs.changes.outputs.fast_count }}" not in job:
        problems += fail("fast-shard: its artifact name does not carry its shard count")
    if "pattern: guards-pr-*\n" not in check:
        problems += fail("fast: it does not download its own shards (guards-pr-*)")
    return problems


def every_guard_shard_count_problems(jobs, check_name, shard_job, job, check):
    """The every-guard shards are 1..N, by default, and the check expects N of each results file."""
    problems = 0
    listed = re.search(r"shard: \[([\d, ]+)\]", job)
    # A dispatch may run some every-guard shards alone; by default the list is every one.
    if not listed and "shard: ${{ fromJSON(needs.changes.outputs.shards) }}" in job:
        changes = next((j for j in jobs if j.startswith("changes:\n")), "")
        listed = re.search(r"shards: \$\{\{ steps\.reuse\.outputs\.shards \|\| '\[([\d, ]+)\]' \}\}", changes)
    counts = set(re.findall(r"--shard \$\{\{ matrix\.shard \}\}/(\d+)", job))
    if not listed or len(counts) != 1:
        return problems + fail(f"{shard_job}: no shard list, or not one shard count: {sorted(counts)}")
    n = int(counts.pop())
    if [int(x) for x in listed.group(1).split(",")] != list(range(1, n + 1)):
        problems += fail(f"{shard_job}: shards {listed.group(1)} are not 1..{n}")
    checks = re.findall(r"guard_shards\.py check \S+ shards --count (\d+) --file (\S+)", check)
    results = re.findall(r"--results results/(\S+)", job)
    if not checks or any(int(count) != n for count, _file in checks):
        problems += fail(f"{check_name}: its checks do not each expect {n} shards: {checks}")
    if sorted(f for _count, f in checks) != sorted(results):
        problems += fail(f"{check_name}: checks {checks} are not one per results file {results}")
    upload = re.search(r"name: (guards-\w+-)\$\{\{ matrix\.shard \}\}-of-(\d+)", job)
    if not upload or upload.group(2) != str(n):
        problems += fail(f"{shard_job}: its artifact name does not carry its shard count")
    elif f"pattern: {upload.group(1)}*\n" not in check:
        problems += fail(f"{check_name}: it does not download its own shards ({upload.group(1)}*)")
    return problems


# What each guard check runs of `scripts/guard_costs.py`: both report their shards' jobs, and the
# every-guard check also keeps the costs its run measured.
GUARD_COST_STEPS = {
    "full": ("guard_costs.py report shards\n", "guard_costs.py derive shards", "name: guard-costs"),
    "fast": ("guard_costs.py report shards --file fast.json --file changed.json",),
}


def guard_costs_problems(text, job="full"):
    """What keeps a guard check from reporting its shards' time or keeping their costs, above all on
    a run where a shard failed, which is when the time matters."""
    block = _job_block(text, job)
    if block is None:
        return [f"the {job} job is gone"]
    steps = block.split("\n      - ")
    download = [step for step in steps if "download-artifact@" in step]
    checkout = [step for step in steps if "actions/checkout@" in step]
    costs = [step for step in steps if "guard_costs.py" in step or "name: guard-costs" in step]
    problems = []
    if not download or "id: shards" not in download[0] or "if: always()" not in download[0]:
        problems.append("the shards' download is not `id: shards` with `if: always()`")
    if not checkout or "if: always()" not in checkout[0]:
        problems.append("the checkout does not run when a shard failed")
    check = next((i for i, step in enumerate(steps) if "guard_shards.py check" in step), None)
    for what in GUARD_COST_STEPS[job]:
        step = next((step for step in costs if what in step), None)
        if step is None:
            problems.append(f"no step runs `{what.strip()}`")
        elif "if: always() && steps.shards.outcome == 'success'" not in step:
            problems.append(f"`{what.strip()}` is not gated on the shards' download alone")
        elif "continue-on-error: true" not in step:
            problems.append(f"`{what.strip()}` can fail the required check, though it only reports")
        elif check is None or steps.index(step) < check:
            problems.append(f"`{what.strip()}` runs before the shard check, which it must not delay")
    return problems


def _step_holding(block, text):
    """The step of a job block that holds `text`, from its `- ` line to the next step."""
    starts = [i for i in range(len(block)) if block.startswith("\n      - ", i)] + [len(block)]
    at = block.index(text)
    begin = max(i for i in starts if i < at)
    return block[begin:min(i for i in starts if i > at)]


def case_each_guard_check_reports_its_shards_and_the_every_guard_one_keeps_their_costs():
    with open(os.path.join(WORKFLOWS, "guards.yml"), encoding="utf-8") as handle:
        text = handle.read()
    failures = 0
    for job in GUARD_COST_STEPS:
        problems = guard_costs_problems(text, job)
        if problems:
            failures += sum(fail(f"guards.yml {job}: {problem}") for problem in problems)
            continue
        block = _job_block(text, job)
        report = _step_holding(block, GUARD_COST_STEPS[job][0])
        check = _step_holding(block, "guard_shards.py check")
        mutants = {
            "runs only on success": block.replace(report, report.replace(
                "        if: always() && steps.shards.outcome == 'success'\n", "", 1), 1),
            "can fail the required check": block.replace(report, report.replace(
                "        continue-on-error: true\n", "", 1), 1),
            "runs before the shard check": block.replace(report, "", 1).replace(check, report + check, 1),
        }
        for what, mutant in mutants.items():
            if mutant == block:
                failures += fail(f"{job}: the mutant whose report step {what} changed nothing")
            elif not guard_costs_problems(text.replace(block, mutant, 1), job):
                failures += fail(f"{job}: a report step that {what} was not reported")
    return failures


def case_guard_results_with_timings_read_as_those_without():
    """A run's timings are new keys; the check must read a results file from before them alike."""
    problems = 0
    verdicts = []
    for timed in (False, True):
        with tempfile.TemporaryDirectory() as root:
            selection = _guard_selection(root, ["a", "b"])
            _guard_shard(root, 1, 2, {"a": "fired"}, 2)
            _guard_shard(root, 2, 2, {"b": "nothing caught"}, 2)
            if timed:
                for index in (1, 2):
                    path = os.path.join(root, "shards", f"guards-pr-{index}-of-2", "changed.json")
                    with open(path, encoding="utf-8") as handle:
                        result = json.load(handle)
                    result.update(seconds=100.0, phases={"setup": 10.0, "parallel": 90.0}, idle_tail=None)
                    for guard in result["guards"]:
                        guard.update(suite_class="maven/SomeTest", seconds=40.0, baseline_seconds=None)
                    with open(path, "w", encoding="utf-8") as handle:
                        json.dump(result, handle)
            verdicts.append(_guard_check(root, selection))
    if verdicts[0] != verdicts[1] or not verdicts[0]:
        problems += fail(f"timed results read differently: {verdicts}")
    return problems


# What a change to these paths runs: `nothing`, `ci` (test_ci.py and actionlint alone), `docs` (the
# tests and the guards that read a document, and test_ci.py), or `code` (what the paths beside the
# documents need, never a narrowing the documents give).
DOCUMENT_CHANGES = {
    ("CHANGELOG.md", "changelog.d/a-fix.md"): "nothing",
    ("docs/ci.md", "docs/images/chart.svg", "docs/images/demo.gif"): "nothing",
    ("docs/plans/x.md",): "nothing",
    ("docs/images/a.png",): "nothing",
    ("docs/images/a.jpg",): "nothing",
    ("docs/images/a.webp",): "nothing",
    ("docs/images/a.gif",): "nothing",
    ("docs/images/a.svg",): "nothing",
    ("README.md",): "ci",
    ("SECURITY.md", "CHANGELOG.md"): "ci",
    ("docs/reference.md",): "docs",
    ("docs/contract.md", "README.md"): "docs",
    ("docs/getting-started.md",): "docs",
    ("llms.txt",): "docs",
    ("README.md", "docs/reference.md", "docs/commands.md", "docs/history.md", "llms.txt", "CHANGELOG.md"): "docs",
    ("integrations/README.md",): "nothing",
    ("integrations/recipes/rules.md",): "docs",
    ("integrations/agent-plugin/skills/tests/SKILL.md",): "docs",
    ("changelog.d/a-fix.md", "docs/reference.md", "integrations/agent-plugin/skills/tests/SKILL.md",
     "integrations/recipes/rules.md", "llms.txt"): "docs",
    ("integrations/agent-plugin/scripts/hook.sh",): "code",
    ("integrations/README.MD",): "code",
    ("integrations/agent-plugin/hooks/hooks.json",): "code",
    ("integrations/agent-plugin/skills/tests/example.txt",): "code",
    ("integrations/agent-plugin/skills/tests/chart.svg",): "code",
    ("integrations/recipes/rules.md", "integrations/recipes/codex.toml"): "code",
    ("docs/reference.md", "plugin/src/main/kotlin/A.kt"): "code",
    ("docs/reference.md", "_config.yml"): "code",
    ("docs/reference.md", "bench/run.py"): "code",
    ("docs/reference.md", ".github/ci.py"): "code",
    # A file moved into docs/ is listed under its old name too.
    ("docs/a.md", "src/A.java"): "code",
    ("docs/tool.py",): "code",
    ("docs/data.json",): "code",
    ("docs/reference.md", "docs/data.json"): "code",
    ("samples/demo-maven/README.md",): "code",
    ("plugin/src/main/resources/a.md",): "code",
    ("changelog.d/notes.txt",): "code",
    ("changelog.d/deep/a.md",): "code",
    ("docs/a\nb.md",): "code",
    ("LICENSE",): "code",
    ("notes.txt",): "code",
    (".github/workflows/verify.yml",): "code",
    (): "code",
    ("",): "code",
}


def push_starts(patterns, path):
    """Whether GitHub starts a push workflow with this `paths` list for a change to `path`: the last
    pattern matching it decides."""
    def matches(pattern):
        glob = "".join({"**/": "(?:.*/)?", "**": ".*", "*": "[^/]*"}.get(part, re.escape(part))
                       for part in re.split(r"(\*\*/|\*\*|\*)", pattern))
        return re.fullmatch(glob, path, re.S)
    deciding = [pattern for pattern in patterns if matches(pattern.lstrip("!"))]
    return bool(deciding) and not deciding[-1].startswith("!")


def case_only_a_docs_change_skips_the_checks():
    """A wrong "documents only" skips checks, which GitHub counts as passing: each way in is tested,
    and every rule that asks answers alike."""
    problems = 0
    with open(os.path.join(WORKFLOWS, "verify.yml"), encoding="utf-8") as handle:
        listed = re.search(r"^  push:\n.*?^    paths: \[(.*?)\]$", handle.read(), re.M | re.S).group(1)
    patterns = [item.strip().strip("'") for item in listed.split(",")]
    documents = {"unit": False, "maven": False, "gradle": False}
    for paths, runs in DOCUMENT_CHANGES.items():
        paths = list(paths)
        if ci.needs_checks(paths) != (runs != "nothing"):
            problems += fail(f"needs_checks({paths}) should be {runs != 'nothing'}")
        if ci.documents_only(paths) != (runs != "code"):
            problems += fail(f"documents_only({paths}) should be {runs != 'code'}")
        scope = ci.scope(paths)
        if runs != "code" and scope != documents:
            problems += fail(f"scope({paths}) is {scope}: a change to documents alone runs {runs}")
        if ci.needs_doc_tests(paths) != (runs == "docs"):
            problems += fail(f"needs_doc_tests({paths}) should be {runs == 'docs'}")
        if runs != "code" and ci.narrows_guards(paths) != (runs != "nothing"):
            problems += fail(f"narrows_guards({paths}) should be {runs != 'nothing'}")
        # A push to main has no `changes` job before its trigger: its path filter must answer alike.
        # But for a name no page has, which GitHub's `*` may match.
        if any(paths) and "docs/a\nb.md" not in paths and any(push_starts(patterns, path) for path in paths) != ci.needs_checks(paths):
            problems += fail(f"verify.yml's push paths {'skip' if ci.needs_checks(paths) else 'start for'} {paths}")
    for doc in sorted(ci.CHECKED_DOCS | ci.CI_DOCS):
        if not ci.is_documentation(doc) or not push_starts(patterns, doc):
            problems += fail(f"{doc}, which the checks read, is no document or verify.yml's push paths skip it")
    if set(ci.CHECKED_DOCS) & set(ci.CI_DOCS):
        problems += fail("a document is listed both as the unit tests' and as test_ci.py's alone")
    return problems


def superseded_run_problems(text):
    """Why a workflow `pull_request` triggers would keep an outdated push's run holding runners."""
    if not re.search(r"^  pull_request:", text, re.M):
        return []
    found = re.search(r"^concurrency:\n  group: (.*)\n  cancel-in-progress: true\n", text, re.M)
    if not found:
        return ["a newer push does not cancel its older run"]
    if "github.ref" not in found.group(1) or "github.run_id" not in found.group(1):
        return ["its group is not the pull request's ref, and its own run otherwise"]
    return []


def case_every_pull_request_workflow_cancels_its_superseded_run():
    """A push queues every pull-request workflow again; the older push's runs only hold runners."""
    problems = 0
    names = sorted(name for name in os.listdir(WORKFLOWS) if name.endswith(".yml"))
    for name in names:
        with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as handle:
            text = handle.read()
        problems += sum(fail(f"{name}: {problem}") for problem in superseded_run_problems(text))
    with open(os.path.join(WORKFLOWS, "scan.yml"), encoding="utf-8") as handle:
        scan = handle.read()
    group = re.search(r"^  group: .*\n", scan, re.M).group(0)
    for edited, expected in (
        (scan.replace("concurrency:\n", "", 1).replace(group, "", 1).replace("  cancel-in-progress: true\n", "", 1),
         "does not cancel"),
        (scan.replace(group, "  group: scan\n", 1), "its group"),
        (scan.replace(group, "  group: scan-${{ github.ref }}\n", 1), "its group"),
    ):
        if edited == scan:
            problems += fail(f"the fixture edit for {expected!r} no longer applies to scan.yml")
        elif not any(expected in problem for problem in superseded_run_problems(edited)):
            problems += fail(f"an edited scan.yml was not reported for {expected!r}")
    if superseded_run_problems("on:\n  push:\n    branches: [main]\n"):
        problems += fail("a workflow pull requests do not trigger was asked for a group")
    return problems


def case_a_change_runs_the_verify_jobs_its_paths_can_affect():
    """A wrong "not needed" skips a suite, which GitHub counts as a passing required check: each
    list is tested, and anything no list names runs everything."""
    problems = 0
    every, none = (True, True, True), (False, False, False)
    verdict = "plugin/src/functionalTest/kotlin/io/github/zeuspizza/yoriwake/gradle/breaking/verdict/Verdict.kt"
    cases = {
        ("bench/run.py",): none,
        ("bench/run.py", "README.md"): none,
        ("scripts/prove_guards.py",): none,
        (".github/workflows/guards.yml",): none,
        (".github/test_ci.py",): none,
        ("_config.yml", ".github/pages/prepare.py", ".github/workflows/pages.yml"): none,
        ("llms.txt",): none,
        ("llms.txt", "bench/run.py"): (True, False, False),
        (".github/workflows/verify.yml",): every,
        (".github/ci.py",): every,
        (".github/central-mirror.init.gradle",): every,
        (".github/functional-shards.json",): every,
        (".github/functional-shards.json", "plugin/src/functionalTest/kotlin/A.kt"): every,
        ("scripts/yoriwake.init.gradle.kts",): every,
        ("maven/src/main/kotlin/A.kt",): (True, True, False),
        ("plugin/src/test/kotlin/A.kt", "bench/run.py"): (True, False, True),
        ("maven/src/main/kotlin/A.kt", "plugin/src/main/kotlin/B.kt"): every,
        ("core/src/main/kotlin/A.kt",): every,
        ("agent/src/main/java/A.java", "bench/run.py"): every,
        ("samples/demo/build.gradle.kts",): every,
        ("plugin/build.gradle.kts",): (True, False, True),
        ("docs/plans/x.md",): none,
        # Only the unit build's tests and this script read the checked docs: alone they run those tests.
        ("docs/reference.md",): none,
        ("docs/contract.md", "README.md"): none,
        ("docs/contract.md", "bench/run.py"): (True, False, False),
        # Its own job runs with the unit build.
        ("fixtures/same-build/jar-rewriting/app/build.gradle.kts",): (True, False, False),
        ("scripts/same_build.py", "scripts/test_same_build.py"): (True, False, False),
        ("fixtures/sample-project/build.gradle.kts",): every,
        # Only this script reads SECURITY.md and the README, and it runs on both.
        ("SECURITY.md", "bench/run.py"): none,
        ("docs/tool.py", "docs/reference.md"): every,
        ("maven/NOTES.md",): (True, True, False),
        ("docs/reference.md", "plugin/src/main/kotlin/A.kt"): (True, False, True),
        ("plugin/src/main/kotlin/A.kt", "docs/reference.md"): (True, False, True),
        ("docs/reference.md", "maven/src/main/kotlin/A.kt"): (True, True, False),
        ("docs/reference.md", "core/src/main/kotlin/A.kt"): every,
        (verdict,): every,
        (): every,
        ("",): every,
    }
    for paths, expected in cases.items():
        answer = ci.scope(list(paths))
        got = (answer["unit"], answer["maven"], answer["gradle"])
        if got != expected:
            problems += fail(f"scope({list(paths)}) is {got}, should be {expected}")
        # The coverage gate runs on `gradle` and reads the unit build's coverage data.
        if (answer["gradle"] or answer["maven"]) and not answer["unit"]:
            problems += fail(f"scope({list(paths)}) needs a suite but not the build that feeds it")
    # A shard table change needs the suites of the modules whose entries it changes.
    table = ci.FUNCTIONAL_SHARD_TABLE
    for paths, modules, expected in (
            ([table], {"plugin"}, (True, False, True)),
            ([table], {"maven"}, (True, True, False)),
            ([table], {"plugin", "maven"}, every),
            ([table], set(), every),
            ([table, "plugin/src/functionalTest/kotlin/A.kt"], {"plugin"}, (True, False, True)),
            ([table, "plugin/src/functionalTest/kotlin/A.kt"], {"maven"}, every),
            ([table, "core/src/main/kotlin/A.kt"], {"plugin"}, every),
            (["bench/run.py"], {"plugin"}, none)):
        answer = ci.scope(paths, modules)
        got = (answer["unit"], answer["maven"], answer["gradle"])
        if got != expected:
            problems += fail(f"scope({paths}, {modules}) is {got}, should be {expected}")
    # A git that cannot list the change is no answer, and runs everything.
    printed = io.StringIO()
    with contextlib.redirect_stdout(printed):
        ci.main(["scope", "no-such-base", "no-such-head"])
    if printed.getvalue().split() != ["unit=true", "maven=true", "gradle=true", "docs=false"]:
        problems += fail(f"scope on refs git cannot read printed {printed.getvalue().split()}")
    # The lists follow what reads them: a .github/ file verify.yml, a script it runs or a build file
    # names is no "no suite reads it", and a plugin/ path the Maven build compiles is not the
    # plugin's alone.
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    readers = [os.path.join(WORKFLOWS, "verify.yml")]
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = [d for d in dirnames if d not in {".git", "build", ".gradle", "node_modules", "sandbox"}]
        readers += [os.path.join(dirpath, f) for f in filenames if f.endswith(".gradle.kts")]
    named = set()
    for reader in readers:
        with open(reader, encoding="utf-8") as handle:
            named |= set(re.findall(r"\.github/[\w./-]*\w", handle.read()))
    # test_ci.py reads every workflow, and runs on every change that is not docs only.
    for script in sorted(n for n in named - {".github/test_ci.py"}
                         if n.endswith((".py", ".sh")) and os.path.exists(os.path.join(root, n))):
        with open(os.path.join(root, script), encoding="utf-8") as handle:
            named |= set(re.findall(r"\.github/[\w./-]*\w", handle.read()))
    # ci.py names the workflows directory and the guard machinery only for guards.yml's own
    # questions (reuse-shards, narrows-guards), and the matrix workflow only for codeql.yml's
    # exclusion: no verify job asks either.
    named -= {".github/test_ci.py", ".github/workflows", ci.CODEQL_EXCLUDED[1]} | ci.GUARD_MACHINERY
    for path in sorted(named):
        if ci.no_suite_reads(path):
            problems += fail(f"{path} is read by verify.yml's jobs or the build, yet listed as read by no suite")
    with open(os.path.join(root, "maven", "build.gradle.kts"), encoding="utf-8") as handle:
        compiled = re.findall(r"\"(plugin/[^\"]+)\"", handle.read())
    if not compiled:
        problems += fail("maven/build.gradle.kts names no plugin/ path: the check below reads nothing")
    for path in compiled:
        if not (path.rstrip("/") + "/").startswith(ci.PLUGIN_SHARED_WITH_MAVEN):
            problems += fail(f"maven/build.gradle.kts compiles {path}, which a plugin-only change would skip")
    # A checked doc runs no functional suite, so no functional suite may read one.
    for module in ("plugin", "maven"):
        for dirpath, _, filenames in os.walk(os.path.join(root, module, "src", "functionalTest")):
            for name in filenames:
                with open(os.path.join(dirpath, name), encoding="utf-8", errors="replace") as handle:
                    text = handle.read()
                for doc in sorted(ci.CHECKED_DOCS):
                    if os.path.basename(doc) in text:
                        problems += fail(f"{os.path.relpath(os.path.join(dirpath, name), root)} reads {doc}, "
                                         "which a change to it alone would not run")
    return problems


def verify_scope_problems(text):
    """Why verify.yml would run a job its change cannot affect, or skip one it can."""
    problems = []
    jobs = re.findall(r"^  ([\w-]+):\s*$", text.split("\njobs:\n", 1)[-1], re.M)
    for job in sorted(set(ci.VERIFY_JOBS) - set(jobs)):
        problems.append(f"ci.VERIFY_JOBS lists {job}, which verify.yml has not")
    for job in jobs:
        if job == "changes":
            continue
        block = _job_block(text, job) or ""
        condition = re.search(r"^    if: (.*)$", block, re.M)
        if job not in ci.VERIFY_JOBS:
            problems.append(f"job {job} has no answer it runs on in ci.VERIFY_JOBS")
            continue
        # A push to main finds the job by this name among a pull request run's jobs.
        name, answer = ci.VERIFY_JOBS[job]
        named = re.search(r"^    name: (.*)$", block, re.M)
        if not named or named.group(1).strip() != name:
            problems.append(f"job {job} is named {named and named.group(1)!r}, not {name!r} as in ci.VERIFY_JOBS")
        shards = ci.SHARD_NAME.search(name)
        if shards and f"shard: [{', '.join(map(str, range(1, int(shards.group(1)) + 1)))}]" not in block:
            problems.append(f"job {job}'s matrix is not shards 1 to {shards.group(1)}")
        counts = set(re.findall(r"matrix\.shard \}\}(?:/|-of-)(\d+)", block))
        if shards and counts != {shards.group(1)}:
            problems.append(f"job {job} counts its shards two ways: {sorted(counts)}")
        if not condition or f"needs.changes.outputs.{answer} != 'false'" not in condition.group(1):
            problems.append(f"job {job} does not run on the {answer} answer")
        # A failed `changes` job answers nothing, and `== 'true'` would then skip the job.
        if re.search(r"needs\.changes\.outputs\.\w+ == 'true'", block):
            problems.append(f"job {job} runs only when an answer is true, so a failed detector skips it")
    build = _job_block(text, "build") or ""
    for step in re.split(r"\n(?=      - )", build.split("    steps:\n", 1)[-1]):
        if (not step.strip().startswith("- ") or "actions/checkout@" in step or "python3 .github/test_ci.py" in step
                or "name: actionlint\n" in step):
            continue
        if not re.search(r"needs\.changes\.outputs\.(?:unit|docs) != 'false'", step):
            problems.append(f"a build step runs when no Gradle suite is needed: {step.strip().splitlines()[0]}")
    if "if: failure() && (needs.changes.outputs.unit != 'false' || needs.changes.outputs.docs != 'false')" not in build:
        problems.append("the build job keeps no results of the documents' tests that failed")
    if "python3 .github/test_ci.py" not in build:
        problems.append("the build job no longer runs test_ci.py")
    # The jobs a change to documents alone runs, and those a detector that said nothing does.
    alone = {"code": "true", "unit": "false", "maven": "false", "gradle": "false", "docs": "true"}
    for what, answers, expected in (
            ("on documents the unit tests read", alone, {"build", "maven", "build-windows", "run-summary"}),
            ("on documents test_ci.py alone reads", dict(alone, docs="false"), {"build", "maven", "run-summary"}),
            ("on documents no check reads", dict(alone, code="false", docs="false"), set()),
            ("when the detector failed", dict.fromkeys(alone, ""), set(ci.VERIFY_JOBS) - {"gradle-seed"})):
        ran = {job for job in jobs if job != "changes" and _runs_on(_job_condition(text, job), answers)}
        if ran != expected:
            problems.append(f"{what}, {sorted(ran ^ expected)} should be {'skipped' if ran - expected else 'run'}")
    for job, tests, whole in (("build", "python3 .github/ci.py doc-tests -- ", "./gradlew build "),
                              ("build-windows", "python .github/ci.py doc-tests --gradle -- ", "./gradlew build ")):
        steps = re.split(r"\n(?=      - )", (_job_block(text, job) or "").split("    steps:\n", 1)[-1])
        for command, on_documents in ((tests, True), (whole, False)):
            held = [step for step in steps if command in step]
            condition = re.search(r"^(?:      - |        )if: (.*)$", held[0], re.M) if len(held) == 1 else None
            if (not condition or _runs_on(condition.group(1), alone) != on_documents
                    or _runs_on(condition.group(1), dict(alone, unit="true", docs="false")) == on_documents
                    or _runs_on(condition.group(1), dict.fromkeys(alone, "")) == on_documents):
                problems.append(f"job {job} does not run `{command.strip()}` "
                                f"{'only for documents alone' if on_documents else 'for everything but documents alone'}")
    maven = _job_block(text, "maven") or ""
    if not re.search(r"if: needs\.changes\.outputs\.maven != 'false' && needs\.maven-shard\.result != 'success'",
                     maven):
        problems.append("the maven check fails on skipped shards, or passes on failed ones")
    if "scope \"$BASE\" \"$HEAD\"" not in (_job_block(text, "changes") or ""):
        problems.append("the changes job does not ask ci.py scope")
    return problems + push_reuse_problems(text)


def _job_condition(text, job):
    found = re.search(r"^    if: (.*)$", _job_block(text, job) or "", re.M)
    return found.group(1) if found else "true"


def _runs_on(condition, answers, event="pull_request"):
    """What a job's or step's `if` says for these answers of the `changes` job, with nothing failed or
    cancelled. A term it does not know raises: a condition nobody can read proves nothing."""
    text = re.sub(r"^\$\{\{(.*)\}\}$", r"\1", condition.strip())
    text = re.sub(r"needs\.changes\.outputs\.(\w+)", lambda m: repr(answers[m.group(1)]), text)
    text = text.replace("github.event_name", repr(event)).replace("always()", "True").replace("!cancelled()", "True")
    text = text.replace("&&", " and ").replace("||", " or ")
    left = re.sub(r"'[^']*'|\bTrue\b|\band\b|\bor\b|==|!=|[()\s]", "", text)
    if left:
        raise ValueError(f"cannot read the condition {condition!r}: {left!r}")
    return bool(eval(text, {"__builtins__": {}}))


def push_reuse_problems(text):
    """Why a push to main could skip a job group its pull request's run did not prove."""
    problems = []
    changes = _job_block(text, "changes") or ""
    steps = re.split(r"\n(?=      - )", changes.split("    steps:\n", 1)[-1])
    if not any("echo \"tested tree $(git rev-parse 'HEAD^{tree}')\"" in step for step in steps):
        problems.append("the changes job does not print the tree it tests")
    reuse = next((step for step in steps if "id: reuse" in step), "")
    for needed, why in (("if: github.event_name == 'push'", "runs on more than a push"),
                        ("continue-on-error: true", "can fail the changes job"),
                        ("timeout-minutes:", "has no time limit"),
                        ("ci.py reuse-on-push", "does not ask ci.py reuse-on-push"),
                        ("runs?branch=main&event=push&status=success", "does not ask for main's green push runs")):
        if needed not in reuse:
            problems.append(f"the reuse step {why}")
    decide = next((step for step in steps if "id: decide" in step), "")
    outputs = changes.split("    outputs:\n", 1)[-1].split("    steps:\n", 1)[0]
    for name in ci.REUSABLE + ("docs", "reused"):
        if f"          {name.upper()}: ${{{{ steps.reuse.outputs.{name} }}}}\n" not in decide:
            problems.append(f"decide does not read the reuse step's {name}")
        if f"      {name}: ${{{{ steps.decide.outputs.{name} }}}}\n" not in outputs:
            problems.append(f"the changes job does not hand on decide's {name}")
    if ("UNIT: ${{ steps.reuse.outputs.unit }}" not in decide
            or "unit=true maven=true gradle=true docs=false" not in decide):
        problems.append("decide does not run everything unless the reuse step answered")
    if not re.search(r"\npermissions:\n  contents: read\n\n", text):
        problems.append("the workflow grants more than contents: read")
    if "    permissions:\n      contents: read\n      actions: read\n      pull-requests: read\n" not in changes:
        problems.append("the changes job cannot read runs and pull requests")
    holders = [job for job in re.findall(r"^  ([\w-]+):\s*$", text.split("\njobs:\n", 1)[-1], re.M)
               if re.search(r"^\s+(actions|pull-requests): ", _job_block(text, job) or "", re.M)]
    # The run summary reads its own run's jobs and their warnings, and no pull request.
    summary = _job_block(text, "run-summary") or ""
    if holders != ["changes", "run-summary"] or "pull-requests: " in summary:
        problems.append(f"reading runs or pull requests is granted to {holders}, not to the changes job alone "
                        "(and the run summary its own run)")
    return problems


def case_verify_runs_each_job_on_the_answer_its_suites_need():
    """A job that reads the wrong answer runs for nothing, or skips a suite a change can break."""
    with open(os.path.join(WORKFLOWS, "verify.yml"), encoding="utf-8") as handle:
        text = handle.read()
    problems = sum(fail(f"verify.yml: {problem}") for problem in verify_scope_problems(text))
    block = _job_block(text, "maven-shard")
    for edited, expected in (
        (text.replace(block, block.replace("outputs.maven != 'false'", "outputs.gradle != 'false'"), 1),
         "maven-shard does not run on the maven answer"),
        (text.replace(block, block.replace("outputs.maven != 'false'", "outputs.maven == 'true'"), 1),
         "only when an answer is true"),
        (text.replace("        if: needs.changes.outputs.unit != 'false' || needs.changes.outputs.docs != 'false'\n        with:\n          distribution", "        with:\n          distribution", 1),
         "a build step runs"),
        (text.replace("needs.changes.outputs.maven != 'false' && needs.maven-shard.result", "needs.maven-shard.result", 1),
         "the maven check"),
        (text.replace("\n  run-summary:\n", "\n  extra:\n    if: always()\n\n  run-summary:\n", 1), "extra has no answer"),
        (text.replace("    name: coverage gate\n", "    name: coverage\n", 1), "not 'coverage gate'"),
        (text.replace("        shard: [1, 2, 3, 4, 5, 6]\n", "        shard: [1, 2]\n", 1), "is not shards 1 to 6"),
        (text.replace("        if: github.event_name == 'push'\n        continue-on-error: true\n",
                      "        if: github.event_name == 'push'\n", 1), "can fail the changes job"),
        (text.replace("        if: github.event_name == 'push'\n        continue-on-error", "        continue-on-error", 1),
         "runs on more than a push"),
        (text.replace("    permissions:\n      contents: read\n      actions: read\n", "    permissions:\n      contents: read\n", 1),
         "cannot read runs"),
        (text.replace("\npermissions:\n  contents: read\n", "\npermissions:\n  contents: read\n  actions: read\n", 1),
         "grants more than contents: read"),
        (text.replace("    runs-on: ubuntu-24.04\n    timeout-minutes: 5\n    steps:\n      - name: every shard",
                      "    runs-on: ubuntu-24.04\n    timeout-minutes: 5\n    permissions:\n      actions: read\n"
                      "    steps:\n      - name: every shard", 1), "not to the changes job alone"),
        (text.replace("          unit=true maven=true gradle=true docs=false", "          unit=$UNIT maven=true gradle=true docs=false", 1),
         "decide does not run everything"),
        (text.replace("          DOCS: ${{ steps.reuse.outputs.docs }}\n", "", 1), "decide does not read the reuse step's docs"),
        (text.replace("      docs: ${{ steps.decide.outputs.docs }}\n", "", 1), "does not hand on decide's docs"),
        (text.replace("name: coverage-linux-functionalTest-${{ matrix.shard }}-of-8", "name: coverage-linux-functionalTest-${{ matrix.shard }}-of-6", 1),
         "functional-shard counts its shards two ways"),
        (text.replace("if: failure() && (needs.changes.outputs.unit != 'false' || needs.changes.outputs.docs != 'false')",
                      "if: failure() && needs.changes.outputs.unit != 'false'", 1), "keeps no results of the documents' tests"),
        (text.replace("(needs.changes.outputs.unit != 'false' || needs.changes.outputs.docs != 'false') }}",
                      "needs.changes.outputs.unit != 'false' }}", 1), "['build-windows'] should be run"),
        (text.replace("  same-build:\n    name: the same build with and without yoriwake\n    needs: changes\n"
                      "    if: ${{ !cancelled() && needs.changes.outputs.unit != 'false' }}",
                      "  same-build:\n    name: the same build with and without yoriwake\n    needs: changes\n"
                      "    if: ${{ !cancelled() && (needs.changes.outputs.unit != 'false' || needs.changes.outputs.docs != 'false') }}", 1),
         "['same-build'] should be skipped"),
        (text.replace("        if: needs.changes.outputs.unit == 'false' && needs.changes.outputs.docs != 'false'\n        run:",
                      "        if: needs.changes.outputs.unit == 'false'\n        run:", 1).replace(
            "python3 .github/ci.py doc-tests -- --build-cache", "python3 .github/ci.py doc-tests -- --no-daemon", 1),
         "a build step runs"),
        (text.replace("python .github/ci.py doc-tests --gradle -- ", "python .github/ci.py find-map ", 1),
         "job build-windows does not run `python .github/ci.py doc-tests"),
        (text.replace("runs?branch=main&event=push&status=success", "runs?event=push&status=success", 1), "main's green push runs"),
    ):
        if edited == text:
            problems += fail(f"the fixture edit for {expected!r} no longer applies to verify.yml")
        elif not any(expected in problem for problem in verify_scope_problems(edited)):
            problems += fail(f"an edited verify.yml was not reported for {expected!r}")
    return problems


PUSHED, PUSHED_TREE, PR_HEAD, OTHER_TREE = "a" * 40, "b" * 40, "c" * 40, "d" * 40


def _pr_jobs(skipped=(), failed=(), run_id=7, summary="success"):
    """A pull request run's jobs as the API lists them: a group skipped at job level shows each of
    its matrix jobs once, under its unexpanded name (as run 44852166450, a Maven-only change, did)."""
    jobs = [("what changed", "success")]
    for name, group in ci.VERIFY_JOBS.values():
        if group in skipped:
            jobs.append((name, "skipped"))
            continue
        shards = ci.SHARD_NAME.search(name)
        count = int(shards.group(1)) if shards else 0
        expanded = [ci.SHARD_NAME.sub(f"(shard {i}/{count})", name) for i in range(1, count + 1)] if shards else [name]
        jobs += [(each, "failure" if each in failed else "success") for each in expanded]
    jobs.append((ci.RUN_SUMMARY, summary))
    return {"total_count": len(jobs), "jobs": [{"name": n, "conclusion": c, "run_id": run_id} for n, c in jobs]}


DEFAULT = object()


def _reuse_on_push(pulls=DEFAULT, runs=DEFAULT, jobs=DEFAULT, log=DEFAULT, tree=PUSHED_TREE):
    """The decision for a squash merge of pull request #9, whose run 7 passed every job, except where
    an answer is given; None is an answer GitHub did not give."""
    if pulls is DEFAULT:
        pulls = [{"number": 9, "merge_commit_sha": PUSHED, "merged_at": "2026-11-20T10:00:00Z", "head": {"sha": PR_HEAD}}]
    if runs is DEFAULT:
        runs = {"workflow_runs": [{"id": 7, "head_sha": PR_HEAD, "event": "pull_request", "status": "completed",
                                   "conclusion": "success", "created_at": "2026-11-20T09:00:00Z",
                                   "html_url": "https://example.org/run/7"}]}
    jobs = _pr_jobs() if jobs is DEFAULT else jobs
    log = f"2026-11-20T09:00:05.1234567Z tested tree {PUSHED_TREE}\n" if log is DEFAULT else log
    return ci.reuse_on_push(PUSHED, tree, pulls, runs, jobs, log)


def case_a_push_to_main_skips_only_what_its_pull_request_run_proved():
    """A merge whose tree its pull request's run passed need not prove it again; nothing else may skip."""
    problems = 0
    run = {"head_sha": PR_HEAD, "event": "pull_request", "html_url": "https://example.org/run/7"}
    older_green = dict(run, id=6, status="completed", conclusion="success", created_at="2026-11-20T08:00:00Z")
    everything = {"unit": True, "maven": True, "gradle": True}
    for what, kwargs, expected in (
        ("every job succeeded", {}, {"unit": False, "maven": False, "gradle": False}),
        ("the Maven shards were skipped", {"jobs": _pr_jobs(skipped=("maven",))},
         {"unit": True, "maven": True, "gradle": False}),
        ("the Gradle suites were skipped", {"jobs": _pr_jobs(skipped=("gradle",))},
         {"unit": True, "maven": False, "gradle": True}),
        ("a bench-only change skipped all three", {"jobs": _pr_jobs(skipped=("unit", "maven", "gradle"))}, everything),
        ("the Windows unit build was skipped, the Linux one succeeded", {"jobs": _pr_jobs(skipped=("unit",))},
         {"unit": True, "maven": False, "gradle": False}),
        ("one shard failed", {"jobs": _pr_jobs(failed=("functional on Gradle 9 (shard 2/8)",))},
         {"unit": True, "maven": False, "gradle": True}),
        ("a shard is missing", {"jobs": {"total_count": len(_pr_jobs()["jobs"]) - 1, "jobs": [
            job for job in _pr_jobs()["jobs"] if job["name"] != "functional on Maven (shard 6/6)"]}},
         {"unit": True, "maven": True, "gradle": False}),
        ("no pull request", {"pulls": []}, everything),
        ("two pull requests", {"pulls": [{"number": n, "merge_commit_sha": PUSHED, "merged_at": "x",
                                          "head": {"sha": PR_HEAD}} for n in (9, 10)]}, everything),
        ("a pull request merged as another commit", {"pulls": [{"number": 9, "merge_commit_sha": "e" * 40,
                                                               "merged_at": "x", "head": {"sha": PR_HEAD}}]},
         everything),
        ("the run tested another tree", {"log": f"tested tree {OTHER_TREE}\n"}, everything),
        ("the run did not say what it tested", {"log": "HEAD is now at fc0b35f\n"}, everything),
        ("the run said two trees", {"log": f"tested tree {PUSHED_TREE}\ntested tree {OTHER_TREE}\n"}, everything),
        ("no run", {"runs": {"workflow_runs": []}}, everything),
        ("the newest run failed after an older green one", {"runs": {"workflow_runs": [
            older_green, dict(run, id=7, status="completed", conclusion="failure", created_at="2026-11-20T09:00:00Z")]}, "jobs": _pr_jobs(run_id=6)},
         everything),
        ("the newest run was cancelled", {"runs": {"workflow_runs": [
            dict(run, id=7, status="completed", conclusion="cancelled", created_at="2026-11-20T09:00:00Z"), older_green]}, "jobs": _pr_jobs(run_id=6)},
         everything),
        ("the newest run is still running", {"runs": {"workflow_runs": [
            older_green, dict(run, id=7, status="in_progress", conclusion=None, created_at="2026-11-20T09:00:00Z")]}, "jobs": _pr_jobs(run_id=6)},
         everything),
        ("the newest run passed after an older failed one", {"runs": {"workflow_runs": [
            dict(older_green, conclusion="failure"),
            dict(run, id=7, status="completed", conclusion="success", created_at="2026-11-20T09:00:00Z")]}},
         {"unit": False, "maven": False, "gradle": False}),
        ("only the run summary failed, on a warning", {"runs": {"workflow_runs": [
            dict(run, id=7, status="completed", conclusion="failure", created_at="2026-11-20T09:00:00Z")]},
            "jobs": _pr_jobs(summary="failure")}, {"unit": False, "maven": False, "gradle": False}),
        ("the run summary and a shard failed", {"runs": {"workflow_runs": [
            dict(run, id=7, status="completed", conclusion="failure", created_at="2026-11-20T09:00:00Z")]},
            "jobs": _pr_jobs(failed=("functional on Gradle 9 (shard 2/8)",), summary="failure")}, everything),
        ("a run of another event", {"runs": {"workflow_runs": [dict(older_green, event="push")]}}, everything),
        ("jobs of another run", {"jobs": _pr_jobs(run_id=8)}, everything),
        ("a jobs page short of the total", {"jobs": dict(_pr_jobs(), total_count=40)}, everything),
        ("no pull requests answer", {"pulls": None}, everything),
        ("no runs answer", {"runs": None}, everything),
        ("no jobs answer", {"jobs": None}, everything),
        ("no log", {"log": None}, everything),
        ("no tree", {"tree": ""}, everything),
    ):
        answer, why = _reuse_on_push(**kwargs)
        if answer != expected:
            problems += fail(f"{what}: {answer}, expected {expected} ({why})")
        if (answer["maven"] or answer["gradle"]) and not answer["unit"]:
            problems += fail(f"{what}: maven or gradle runs without the unit build: {answer}")
        if answer == everything and not why.startswith("nothing reused: "):
            problems += fail(f"{what}: running everything does not say why: {why!r}")
        if "\n" in why or not why:
            problems += fail(f"{what}: the reason is not one line: {why!r}")
    answer, why = _reuse_on_push(jobs=_pr_jobs(skipped=("maven",)))
    for expected in ("[run 7](https://example.org/run/7)", "#9", PR_HEAD[:8], "gradle not run again"):
        if expected not in why:
            problems += fail(f"a reusing push does not name {expected!r}: {why}")
    return problems


# The functional tests that can skip and skip in no matrix cell, by the condition no cell meets. The
# matrix refuses the skip should one meet it after all.
SKIPS_IN_NO_CELL = {
    "no cell runs as root, whom no file is denied to": (
        "ComplementFunctionalTest.a record that cannot be read runs every test, as having no record",
        "IsolatedCaptureFunctionalTest.a recording that fails leaves the older map, which then runs the test it saw fail",
        "UnloadableChangeFunctionalTest.under otherModulesStrict an untracked file that cannot be read does not fail the build",
    ),
    "every cell installs several JDKs": (
        "EnvironmentFingerprintFunctionalTest.a selecting run on another installed JDK runs everything",
    ),
    "every cell's image has an Android SDK, and a missing one fails in CI": (
        "MultiplatformAndroidFunctionalTest.a build edit that leaves the test tasks as recorded runs nothing extra, "
        "an Android unit test task among them",
        "MultiplatformAndroidFunctionalTest.an Android module on a plain JVM module runs its tests in a clean build, "
        "on the jar the build makes, and reuses its configuration",
        "MultiplatformAndroidFunctionalTest.an Android unit test on plain JUnit 4 that fails is listed with the change it ran",
        "MultiplatformAndroidFunctionalTest.the init script attaches to a multiplatform library module beside a JVM target",
        "MultiplatformAndroidFunctionalTest.the init script attaches to a multiplatform library module with no JVM target",
        "MultiplatformAndroidFunctionalTest.the init script attaches to a multiplatform module that lists AGP before Kotlin",
        "MultiplatformAndroidFunctionalTest.the init script attaches to a multiplatform module that lists Kotlin before AGP",
        "MultiplatformAndroidFunctionalTest.the plugin applied after AGP attaches to a multiplatform module with an Android target",
        "MultiplatformAndroidFunctionalTest.the plugin applied before AGP attaches to a multiplatform module with an Android target",
        "MultiplatformAndroidFunctionalTest.the plugin attaches to a multiplatform library module with no JVM target",
    ),
    "no cell narrows the test JVMs, which only a local run does": (
        "TestJvmRangeFunctionalTest.test JVM on JDK 11",
        "TestJvmRangeFunctionalTest.test JVM on JDK 17",
        "TestJvmRangeFunctionalTest.test JVM on JDK 21",
    ),
}


def case_a_test_that_can_skip_is_listed_before_the_matrix_refuses_it():
    """The matrix runs in a release check, too late to learn that a new test skips on Windows."""
    problems = 0
    sources = {}
    for directory, _, names in os.walk(functional_shards.SOURCES):
        path = os.path.relpath(directory, REPOSITORY).replace(os.sep, "/")
        # The break attempts run in no matrix cell.
        if not path.endswith("/breaking") and "/breaking/" not in path:
            for name in (name for name in names if name.endswith(".kt")):
                with open(os.path.join(directory, name), encoding="utf-8") as handle:
                    sources[f"{path}/{name}"] = handle.read()
    with open(matrix_check.SKIPS, encoding="utf-8") as handle:
        allowed = [entry for entry, _, _ in matrix_check.skip_allowlist(handle.read())]
    never = [test for tests in SKIPS_IN_NO_CELL.values() for test in tests]
    problems += sum(fail(problem) for problem in matrix_check.unlisted_skips(sources, allowed, never))
    # Each entry taken off its list is reported, but for a case's own name, which no source holds.
    without = matrix_check.unlisted_skips(sources, [], [])
    for entry in (entry for entry in allowed + never if any(entry.split(".", 1)[1] in text for text in sources.values())):
        if not any(f": {entry} can skip" in problem for problem in without):
            problems += fail(f"{entry}, listed as a test that can skip, holds no skip this check sees: the entry is dead, "
                             "or the check blind to its shape")
    test = "plugin/src/functionalTest/kotlin/NewFunctionalTest.kt"

    def judged(body, allowed=(), head=""):
        return matrix_check.unlisted_skips({test: f"package x\n\n{head}class NewFunctionalTest : Support() {{\n{body}\n}}\n"},
                                           allowed, [])
    plain = "    @Test\n    fun `narrows it`(@TempDir dir: File) {\n        run(dir)\n    }\n"
    quotes = '"' * 3
    for what, body, head, expected in (
            ("an assumption in a test", "    @Test\n    fun `a one`(@TempDir dir: File) {\n        assumeTrue(x, \"why\")\n    }\n" + plain, "",
             ["a one"]),
            ("a qualified one in an expression body", "    @Test fun `a one`() = org.junit.jupiter.api.Assumptions.assumeFalse(x)\n" + plain,
             "", ["a one"]),
            ("an abort", "    @Test fun `a one`() { if (x) abort<Unit>(\"why\") }\n" + plain, "", ["a one"]),
            ("a condition on a test", "    @Test\n    @DisabledOnOs(OS.WINDOWS, disabledReason = \"links (all)\")\n    fun `a one`() {\n    }\n"
             + plain, "", ["a one"]),
            ("a condition before the test's annotation", "    @EnabledIfSystemProperty(named = \"a\", matches = \"b\") @Test fun plainName() { }\n" + plain,
             "", ["plainName"]),
            ("a condition on the class", plain, "@DisabledOnOs(OS.WINDOWS)\ninternal ", ["narrows it"]),
            ("a helper", "    private fun links(dir: File): File {\n        assumeFalse(windows)\n        return dir\n    }\n"
             "    @Test fun `a one`() { links(dir) }\n" + plain, "", ["a one"]),
            ("a helper through another, in a template", "    private fun links(): File { assumeFalse(windows); return dir }\n"
             "    private fun linked() = \"x=${links().path}\"\n    @Test fun `a one`() {\n        write(\"a ${linked()} b\")\n    }\n" + plain, "",
             ["a one"]),
            ("a function before each test", "    @BeforeEach\n    fun `on this system`() {\n        assumeTrue(x)\n    }\n" + plain, "",
             ["narrows it"]),
            ("a function before all tests", "    companion object {\n        @JvmStatic @BeforeAll fun `once`() { assumeTrue(x) }\n    }\n" + plain, "",
             ["narrows it"]),
            ("a function after each test", "    @AfterEach fun `after`() { assumeTrue(x) }\n" + plain, "", ["narrows it"]),
            ("a helper a property calls", "    private fun home(): File { assumeTrue(x); return dir }\n    private val sdk = home()\n" + plain, "",
             ["narrows it"]),
            ("annotations by their full names", "    @org.junit.jupiter.api.Test @org.junit.jupiter.api.Disabled fun `a one`() { }\n" + plain, "", ["a one"]),
            ("an assumption over a block", "    @Test fun `a one`() { assumingThat(x) { run(dir) } }\n" + plain, "", ["a one"]),
            ("one in nested comments", "    /* a /* nested */ assumeTrue(x) */\n" + plain, "", []),
            ("a property", "    private val sdk = home().also { assumeTrue(it != null) }\n" + plain, "", ["narrows it"]),
            ("a property after an expression body", "    private fun home() = File(\"x\")\n"
             "    private val sdk = home().also { assumeTrue(it.exists()) }\n" + plain, "", ["narrows it"]),
            ("a nested class's test", "    @Nested\n    inner class Deep {\n        @Test fun `a one`() { assumeTrue(x) }\n    }\n" + plain, "",
             ["NewFunctionalTest$Deep.a one"]),
            ("a fixture's own", f"    @Test fun `writes one`() {{\n        write({quotes}\n            @Disabled class T {{ @Test void a() {{ assumeTrue(false); }} }}\n"
             f"        {quotes}, \"assumeTrue(\\\"x\\\")\") // assumeTrue(x)\n        /* assumeTrue(x) */\n    }}\n", "", []),
            ("another assumption", "    @Test fun `a one`() { assumeThat(x, y) }\n" + plain, "", ["a one"]),
            ("a thrown one", "    @Test fun `a one`() { throw TestAbortedException(\"why\") }\n" + plain, "", ["a one"]),
            ("one handed on", "    @Test fun `a one`() { listOf(x).forEach(Assumptions::assumeTrue) }\n" + plain, "", ["a one"]),
            ("an abort of a nested type", "    @Test fun `a one`() { abort<List<String>>(\"why\") }\n" + plain, "", ["a one"]),
            ("an infix helper", "    private infix fun File.needs(x: Boolean) = assumeTrue(x)\n    @Test fun `a one`() { dir needs x }\n" + plain, "",
             ["a one"]),
            ("a character that is a quote", "    @Test fun `a one`() { split('\"'); assumeTrue(x); split('\\'') }\n" + plain, "", ["a one"]),
            ("no skip", plain, "", [])):
        found = judged(body, head=head)
        names = [name if "." in name else f"NewFunctionalTest.{name}" for name in expected]
        if len(found) != len(names) or not all(f": {name} can skip" in problem for name, problem in zip(names, found)):
            problems += fail(f"{what}: {found}, expected {names}")
        if names and judged(body, names, head):
            problems += fail(f"{what}: listed, and still reported: {judged(body, names, head)}")
    named_by_case = ("    @ParameterizedTest(name = \"{0}\")\n    @MethodSource(\"all\")\n    fun `each of them`(a: String) { assumeTrue(x) }\n")
    if len(judged(named_by_case)) != 1 or judged(named_by_case, ["NewFunctionalTest.on Windows"]):
        problems += fail("a test whose cases name themselves does not ask for one entry of its class")
    for kind in ("RepeatedTest(3)", "TestFactory", "TestTemplate", "Test @DisplayName(\"on Windows\")"):
        if judged(f"    @{kind} fun each() {{ assumeTrue(x) }}\n", ["NewFunctionalTest.on Windows"]) \
                or len(judged(f"    @{kind} fun each() {{ assumeTrue(x) }}\n")) != 1:
            problems += fail(f"a @{kind} is not taken for a test whose cases name themselves")
    other = f"package x\n\nclass OtherFunctionalTest {{\n{plain}}}\n"
    if not any("each of them can skip" in problem for problem in matrix_check.unlisted_skips(
            {test: f"package x\n\nclass NewFunctionalTest {{\n{named_by_case}}}\n", "Other.kt": other}, ["OtherFunctionalTest.on Windows"], [])):
        problems += fail("another class's entry stands for a test whose cases name themselves")
    for cut in ('val a = "x', "/* x", 'val a = "${x"'):
        try:
            matrix_check.without_literals(cut)
            problems += fail(f"{cut!r}, cut short, was read as a whole source")
        except ValueError:
            pass
    beside = "    @Test fun `a one`() { assumeTrue(y) }\n" + named_by_case
    if len(judged(beside, ["NewFunctionalTest.a one"])) != 1 or judged(beside, ["NewFunctionalTest.a one", "NewFunctionalTest.on Windows"]):
        problems += fail("another test's entry stands for a test whose cases name themselves")
    # Calls are followed within a file: a skip another file reaches would name only this one's tests.
    helper = "package x\n\ninternal fun need(dir: File) { assumeTrue(x) }\nclass AFunctionalTest {\n    @Test fun `a one`() { need(dir) }\n}\n"
    base = ("package x\n\nabstract class Base {\n    @BeforeEach fun ready() { assumeTrue(x) }\n    @Test fun `a one`() { }\n}\n")
    for what, there, here, expected in (
            ("a helper of two files", helper, "class BFunctionalTest {\n    @Test fun `b one`() { need(dir) }\n}\n", 1),
            ("a base class's", base, "class BFunctionalTest : Base() {\n    @Test fun `b one`() { }\n}\n", 1),
            ("a helper of one file", helper, "class BFunctionalTest {\n    @Test fun `b one`() { \"need(dir)\" }\n}\n", 0)):
        listed = ["AFunctionalTest.a one", "Base.a one"] if there is base else ["AFunctionalTest.a one"]
        found = [problem for problem in matrix_check.unlisted_skips({"A.kt": there, "B.kt": here}, listed, []) if "B.kt reaches" in problem]
        if len(found) != expected:
            problems += fail(f"{what}: {found}")
    if not judged(plain, head="import org.junit.jupiter.api.Assumptions.assumeTrue as only\n\n"):
        problems += fail("an assumption imported under another name was not reported")
    for body, allowed_here, expected in (
            (plain, ["NewFunctionalTest.gone since"], "NewFunctionalTest.gone since, which no functional test is"),
            (plain, ["GoneFunctionalTest.narrows it"], "GoneFunctionalTest.narrows it, which no functional test is"),
            ("    private fun links() { assumeTrue(x) }\n" + plain, [], "a skip no test of this file reaches")):
        found = judged(body, allowed_here)
        if len(found) != 1 or expected not in found[0]:
            problems += fail(f"expected one problem saying {expected!r}: {found}")
    located = judged("    @Test fun `a one`() {\n        assumeTrue(x)\n    }\n")
    if not located or not located[0].startswith(f"{test}:5: "):
        problems += fail(f"the message does not name the file and the line of the skip: {located}")
    return problems


def case_reuse_on_push_prints_what_decide_reads():
    """decide takes the answers only as ci.py prints them; anything else runs everything."""
    problems = 0
    runs = {"workflow_runs": [{"id": 7, "head_sha": PR_HEAD, "event": "pull_request", "status": "completed",
                               "conclusion": "success", "created_at": "x", "html_url": "https://example.org/run/7"}]}
    pulls = [{"number": 9, "merge_commit_sha": PUSHED, "merged_at": "x", "head": {"sha": PR_HEAD}}]
    for what, files, expected in (
        ("a reusing push", {"pulls.json": pulls, "runs.json": runs, "jobs.json": _pr_jobs(skipped=("maven",)),
                            "changes.log": f"2026-11-20T09:00:05.1Z tested tree {PUSHED_TREE}\n"},
         ["unit=true", "maven=true", "gradle=false", "docs=false"]),
        ("a push no pull request merged", {"pulls.json": []}, ["unit=true", "maven=true", "gradle=true", "docs=false"]),
        ("a proved list that is no list", {"pulls.json": [], "proved.json": "not json"},
         ["unit=true", "maven=true", "gradle=true", "docs=false"]),
    ):
        with tempfile.TemporaryDirectory() as root:
            for name, content in files.items():
                with open(os.path.join(root, name), "w", encoding="utf-8") as handle:
                    handle.write(content if isinstance(content, str) else json.dumps(content))
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                code = ci.main(["reuse-on-push", root, "--sha", PUSHED, "--tree", PUSHED_TREE])
        lines = out.getvalue().splitlines()
        if code != 0 or lines[:4] != expected or len(lines) != 5 or not lines[4].startswith("reused="):
            problems += fail(f"{what}: ci.py reuse-on-push printed {lines} (exit {code})")
    return problems


def _green(run, commit, **changes):
    return dict({"id": run, "event": "push", "head_branch": "main", "status": "completed", "conclusion": "success",
                 "head_sha": commit, "created_at": f"2026-11-20T{run:02}:00:00Z",
                 "html_url": f"https://example.org/run/{run}"}, **changes)


def case_a_push_of_documents_runs_only_their_tests_when_main_was_proved():
    """A newer push cancels an older one's run, so the parent of a documents' push may hold code no run
    tested: the push is compared with the last commit a green push run proved."""
    problems = 0
    tests, script = dict.fromkeys(ci.REUSABLE, False) | {"docs": True}, dict.fromkeys(ci.REUSABLE + ("docs",), False)
    with tempfile.TemporaryDirectory() as root:
        subprocess.run(["git", "init", "-q", "-b", "main"], cwd=root, check=True)
        a = _git_commit(root, [("plugin/A.kt", "a\n"), ("docs/reference.md", "one\n"), ("README.md", "one\n")], "code")
        b = _git_commit(root, [("docs/reference.md", "two\n")], "a document")
        readme = _git_commit(root, [("README.md", "two\n")], "the README")
        code = _git_commit(root, [("plugin/A.kt", "b\n")], "code nothing proved")
        c = _git_commit(root, [("docs/reference.md", "three\n")], "a document after it")
        moved = _git_commit(root, [("plugin/A.kt", None), ("docs/a.md", "b\n")], "code moved into docs/")
        subprocess.run(["git", "checkout", "-q", "-b", "side", a], cwd=root, check=True)
        beside = _git_commit(root, [("CHANGELOG.md", "x\n")], "beside main")
        ancestor = lambda commit, head: subprocess.run(["git", "merge-base", "--is-ancestor", commit, head],
                                                       cwd=root, capture_output=True).returncode == 0
        diff = lambda since, head: subprocess.run(["git", "diff", "--no-renames", "--name-only", "-z", since, head], cwd=root,
                                                  capture_output=True, text=True, check=True).stdout.split("\0")
        for what, sha, runs, expected in (
            ("the parent was proved", b, [_green(1, a)], tests),
            ("a second push of documents stands on the first's run", readme, [_green(2, b), _green(1, a)], script),
            ("documents since an older proved commit", readme, [_green(1, a)], tests),
            ("the parent's code was cancelled", c, [_green(2, readme), _green(1, a)], None),
            ("a cancelled run is not among the green", c, [_green(3, code, conclusion="cancelled"), _green(1, a)], None),
            ("the parent's code was proved", c, [_green(1, a), _green(3, code)], tests),
            ("code was moved into docs/", moved, [_green(1, c)], None),
            ("the proved commit is not an ancestor", b, [_green(1, beside)], None),
            ("the newest green run is beside this push, an older one before it", b, [_green(2, beside), _green(1, a)], tests),
            ("a run of another branch", b, [_green(1, a, head_branch="release/0.9")], None),
            ("a dispatched run", b, [_green(1, a, event="workflow_dispatch")], None),
            ("a run still in progress", b, [_green(1, a, status="in_progress", conclusion=None)], None),
            ("nothing changed since", b, [_green(1, b)], None),
            ("no run", b, [], None),
            ("a run that is no run", b, ["x", {"head_sha": 3}], None),
            ("a pushed commit that is none", "HEAD", [_green(1, a)], None),
        ):
            got = ci.documents_since_proved(sha, {"workflow_runs": runs}, ancestor, diff)
            if (got and got[0]) != expected:
                problems += fail(f"{what}: {got}, expected {expected}")
            if got and ("https://example.org/run/" not in got[1] or "\n" in got[1]):
                problems += fail(f"{what}: the reason does not name the run in one line: {got[1]!r}")
        for runs in (None, [], {}, {"workflow_runs": None}):
            if ci.documents_since_proved(b, runs, ancestor, diff) is not None:
                problems += fail(f"an answer of {runs!r} was taken for a proof")
        if ci.documents_since_proved(b, {"workflow_runs": [_green(1, a)]}, ancestor, lambda *_: None) is not None:
            problems += fail("a comparison git could not make was taken for documents only")
        problems += _reuse_step_problems(root, a, b, c)
    return problems


def _reuse_step_problems(root, a, b, c):
    """The `reuse` and `decide` steps of verify.yml, run on a repository with GitHub's answers stubbed."""
    problems = 0
    with open(os.path.join(WORKFLOWS, "verify.yml"), encoding="utf-8") as handle:
        changes = _job_block(handle.read(), "changes")
    reuse, decide = (_script_of(changes, step) for step in ("reuse", "decide"))
    everything = "unit=true maven=true gradle=true docs=false".split()
    documents = "unit=false maven=false gradle=false docs=true".split()
    os.makedirs(os.path.join(root, ".github"), exist_ok=True)
    shutil.copy(os.path.join(os.path.dirname(WORKFLOWS), "ci.py"), os.path.join(root, ".github"))
    for what, sha, answers, expected in (
        ("documents since the proved commit", b, {"push": {"workflow_runs": [_green(1, a)]}}, documents),
        ("code since the proved commit", c, {"push": {"workflow_runs": [_green(1, a)]}}, everything),
        ("no answer for the green runs", b, {}, everything),
    ):
        with tempfile.TemporaryDirectory() as tmp:
            _stub(tmp, "gh", "import json, sys\n"
                             f"answers = json.loads({json.dumps(json.dumps(answers))})\n"
                             "asked = sys.argv[2]\n"
                             "if 'branch=main' in asked:\n"
                             "    print(json.dumps(answers['push'])) if 'push' in answers else sys.exit('HTTP 500')\n"
                             "else:\n    print('[]')\n")
            _stub(tmp, "sleep", "")
            output = os.path.join(tmp, "output")
            subprocess.run(["git", "checkout", "-q", "--detach", sha], cwd=root, check=True)
            env = {**os.environ, "PATH": tmp + os.pathsep + os.environ["PATH"], "RUNNER_TEMP": tmp, "REPO": "o/r",
                   "SHA": sha, "GH_TOKEN": "x", "GITHUB_API_URL": "https://example.org", "GITHUB_OUTPUT": output}
            ran = subprocess.run(["bash", "-c", reuse], cwd=root, capture_output=True, text=True, env=env)
            said = _outputs(output)
            os.remove(output) if os.path.exists(output) else None
            done = subprocess.run(["bash", "-c", decide], cwd=root, capture_output=True, text=True,
                                  env={**env, "EVENT": "push", "BASE": "", "HEAD": "", "OUTCOME": "success",
                                       **{name.upper(): said.get(name, "") for name in ("unit", "maven", "gradle", "docs", "reused")}})
            decided = _outputs(output)
        got = [f"{name}={decided.get(name)}" for name in ("unit", "maven", "gradle", "docs")]
        if ran.returncode or done.returncode or got != expected or decided.get("code") != "true":
            problems += fail(f"{what}: decided {decided}: {ran.stderr[-300:]}{done.stderr[-300:]}")
    # Only the answers ci.py can give are taken: `docs` beside a suite, or a missing one, is none.
    for answers, expected in ((("false", "false", "false", "true"), documents),
                              (("true", "true", "false", "true"), everything),
                              (("false", "false", "false", ""), everything), (("", "", "", ""), everything)):
        with tempfile.TemporaryDirectory() as tmp:
            output = os.path.join(tmp, "output")
            subprocess.run(["bash", "-c", decide], cwd=root, capture_output=True, text=True,
                           env={**os.environ, "EVENT": "push", "BASE": "", "HEAD": "", "OUTCOME": "success", "REUSED": "r",
                                "GITHUB_OUTPUT": output, **dict(zip(("UNIT", "MAVEN", "GRADLE", "DOCS"), answers))})
            decided = _outputs(output)
        if [f"{name}={decided.get(name)}" for name in ("unit", "maven", "gradle", "docs")] != expected:
            problems += fail(f"decide took {answers} for {decided}")
    return problems


def _script_of(job, step):
    """The `run: |` script of the step with this id."""
    held = next(part for part in re.split(r"\n(?=      - )", job) if f"      - id: {step}\n" in "\n" + part + "\n")
    lines = held.split("        run: |\n", 1)[1].split("\n")
    body = []
    for line in lines:
        if line.strip() and not line.startswith("          "):
            break
        body.append(line[10:])
    return "\n".join(body) + "\n"


def _outputs(path):
    if not os.path.exists(path):
        return {}
    with open(path, encoding="utf-8") as handle:
        return dict(line.split("=", 1) for line in handle.read().splitlines() if "=" in line)


def case_the_tests_that_read_a_document_run_whole():
    """Every part of doc-tests runs, any failure fails it, and Windows leaves the Python ones out."""
    problems = 0
    for what, gradle_only, codes, expected in (
            ("all pass", False, {}, 0),
            ("the build fails", False, {"./gradlew": 1}, 1),
            ("test_ci.py fails", False, {".github/test_ci.py": 1}, 1),
            ("the last script fails", False, {ci.DOC_TEST_SCRIPTS[-1]: 1}, 1),
            ("Gradle's alone", True, {}, 0),
            ("Gradle's alone fail", True, {"./gradlew": 1}, 1)):
        builds, called = [], []
        code = ci.doc_tests(gradle_only, ["-Pa=b"], run=lambda c: builds.append(c) or codes.get(c[0], 0),
                            call=lambda c: called.append(c) or codes.get(c[1], 0))
        wanted = [] if gradle_only else [[sys.executable, ".github/test_ci.py", *ci.DOC_TEST_CASES],
                                         *([sys.executable, script] for script in ci.DOC_TEST_SCRIPTS)]
        if code != expected or len(builds) != 1 or called != wanted:
            problems += fail(f"{what}: exit {code}, {len(builds)} builds, scripts {called}")
        for task, classes in ci.DOC_TEST_CLASSES.items():
            after = builds[0][builds[0].index(task) + 1:]
            wanted = [part for name in classes for part in ("--tests", f"*.{name}")]
            if after[:len(wanted)] != wanted:
                problems += fail(f"{what}: {task} does not run {classes}: {builds[0]}")
        if builds[0][-1] != "-Pa=b" or "--continue" not in builds[0]:
            problems += fail(f"{what}: the Gradle arguments are not passed on: {builds[0]}")
    saved, asked = ci.doc_tests, []
    ci.doc_tests = lambda gradle_only, arguments: asked.append((gradle_only, arguments)) or 0
    try:
        ci.main(["doc-tests", "--gradle", "--", "--build-cache"])
        ci.main(["doc-tests", "--", "-PreleaseVersion=1.2.3"])
        ci.main(["doc-tests"])
    finally:
        ci.doc_tests = saved
    if asked != [(True, ["--build-cache"]), (False, ["-PreleaseVersion=1.2.3"]), (False, [])]:
        problems += fail(f"doc-tests read its arguments as {asked}")
    return problems


def case_only_the_jobs_that_read_an_answer_prove_it():
    """`unit and agent suites (build)` succeeds with its Gradle steps skipped, and shares a prefix
    with the jobs that do prove `unit`: a name matches whole or not at all."""
    problems = 0
    if ci.verify_job_names("unit") != {"unit and agent suites on windows", "the same build with and without yoriwake"}:
        problems += fail(f"unit is proved by {sorted(ci.verify_job_names('unit'))}")
    if ci.verify_job_names("maven") != {f"functional on Maven (shard {i}/6)" for i in (1, 2, 3, 4, 5, 6)}:
        problems += fail(f"maven is proved by {sorted(ci.verify_job_names('maven'))}")
    # A run of documents alone ran their tests on Windows and skipped the same build: it proved no group.
    jobs = _pr_jobs(skipped=("maven", "gradle"))
    jobs["jobs"] = [dict(job, conclusion="skipped") if job["name"] == "the same build with and without yoriwake" else job
                    for job in jobs["jobs"]]
    answer, why = _reuse_on_push(jobs=jobs)
    if answer != {"unit": True, "maven": True, "gradle": True}:
        problems += fail(f"a run of documents' tests alone proved a group: {answer}, {why}")
    jobs = _pr_jobs()
    jobs["jobs"] = [dict(job, conclusion="skipped") if job["name"] == "unit and agent suites on windows" else job
                    for job in jobs["jobs"]]
    answer, why = _reuse_on_push(jobs=jobs)
    if not answer["unit"]:
        problems += fail(f"the Linux unit job alone proved unit: {why}")
    return problems


def time_limit_problems(text):
    """Why a verify.yml job could hold a runner for GitHub's six hours."""
    problems = []
    for job in re.findall(r"^  ([\w-]+):\s*$", text.split("\njobs:\n", 1)[-1], re.M):
        limit = re.search(r"^    timeout-minutes: (\d+)$", _job_block(text, job) or "", re.M)
        if not limit:
            problems.append(f"job {job} has no time limit")
        elif job.endswith("-shard") and int(limit.group(1)) < 30:
            problems.append(f"job {job}'s limit of {limit.group(1)} min would cut a slow but healthy shard")
    return problems


def case_every_verify_job_has_a_time_limit():
    """Functional shards hung for two hours and more, each holding one of the twenty runners."""
    with open(os.path.join(WORKFLOWS, "verify.yml"), encoding="utf-8") as handle:
        text = handle.read()
    problems = sum(fail(f"verify.yml: {problem}") for problem in time_limit_problems(text))
    block = _job_block(text, "coverage")
    for edited, expected in (
        (text.replace(block, re.sub(r"    timeout-minutes: \d+\n", "", block), 1), "coverage has no time limit"),
        (text.replace(_job_block(text, "maven-shard"),
                      re.sub(r"timeout-minutes: \d+", "timeout-minutes: 20", _job_block(text, "maven-shard")), 1),
         "cut a slow but healthy shard"),
    ):
        if edited == text:
            problems += fail(f"the fixture edit for {expected!r} no longer applies to verify.yml")
        elif not any(expected in problem for problem in time_limit_problems(edited)):
            problems += fail(f"an edited verify.yml was not reported for {expected!r}")
    return problems


def sweep_queue_problems(text):
    """Why a sweep would start without naming the pull requests it makes wait, or stop on it."""
    problems = []
    plan = _job_block(text, "plan") or ""
    step = re.search(r"      - name: no pull request waits behind the sweep\n((?:        .*\n)*)", plan)
    if not step:
        return ["the plan job does not list the open pull requests"]
    if "continue-on-error: true" not in step.group(1):
        problems.append("a failed listing can stop the sweep")
    if "pull-requests: read" not in plan:
        problems.append("the plan job cannot read pull requests")
    for repo in ("yoriwake", "yoriwake-action"):
        if f'/{repo}"' not in step.group(1):
            problems.append(f"the open pull requests of {repo} are not listed")
    if "::warning::" not in step.group(1):
        problems.append("an open pull request is not warned about")
    if text.count("max-parallel:") != 1 or "      max-parallel: 20\n" not in (_job_block(text, "project") or ""):
        problems.append("the project matrix alone starts 20 at a time, so the longest project's slices meet a short queue")
    return problems


def case_a_sweep_names_the_pull_requests_it_makes_wait():
    """A sweep is dispatched while no pull request is open; one that is is named, never blocked."""
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        text = handle.read()
    problems = sum(fail(f"sweep.yml: {problem}") for problem in sweep_queue_problems(text))
    for edited, expected in (
        (text.replace("        continue-on-error: true\n        timeout-minutes: 5\n", "        timeout-minutes: 5\n", 1),
         "can stop the sweep"),
        (text.replace("      pull-requests: read\n", "", 1), "cannot read pull requests"),
        (text.replace('"$OWNER/yoriwake-action"', "", 1), "yoriwake-action are not listed"),
        (text.replace("      - name: no pull request waits behind the sweep\n", "      - name: something else\n", 1),
         "does not list"),
        (text.replace("      max-parallel: 20\n", "", 1), "alone starts 20 at a time"),
        (text.replace("      fail-fast: false\n", "      fail-fast: false\n      max-parallel: 20\n", 1),
         "alone starts 20 at a time"),
    ):
        if edited == text:
            problems += fail(f"the fixture edit for {expected!r} no longer applies to sweep.yml")
        elif not any(expected in problem for problem in sweep_queue_problems(edited)):
            problems += fail(f"an edited sweep.yml was not reported for {expected!r}")
    return problems


def case_a_plan_step_with_no_pull_request_open_ends_green():
    """The listing's last command was the test for an empty line: with no pull request open the
    step exited 1, a failure on every run that waited behind nothing."""
    problems = 0
    for workflow, opener in (("sweep.yml", "\n      - name: no pull request waits behind the sweep"),
                             ("history.yml", "\n      - name: no pull request waits behind the run")):
        with open(os.path.join(WORKFLOWS, workflow), encoding="utf-8") as handle:
            script = _sweep_step(handle.read(), opener)
        for listed, warned in (("", False), ("#5 a change", True)):
            with tempfile.TemporaryDirectory() as root:
                _stub(root, "gh", f"print({listed!r})\n")
                done = subprocess.run(["bash", "-c", script], capture_output=True, text=True,
                                      env={**os.environ, "OWNER": "o",
                                           "PATH": root + os.pathsep + os.environ.get("PATH", "")})
            if done.returncode != 0 or ("::warning::o/yoriwake #5" in done.stdout) is not warned:
                problems += fail(f"{workflow}, open pull requests {listed!r}: exit {done.returncode}, "
                                 f"{done.stdout!r}")
    return problems


def case_a_change_no_suite_reads_narrows_the_pull_requests_guards():
    """Fast mode mutates what such a change did not touch, and a change to the shipped sources is
    proved in full by the daily run on main; the guard machinery keeps fast mode or every guard,
    since no guard mutates the machinery itself, and anything else keeps today's run."""
    problems = 0
    cases = {
        ("bench/run.py",): True,
        ("bench/run.py", "docs/plans/x.md"): True,
        (".github/workflows/sweep.yml",): True,
        ("scripts/test_prove_guards.py",): True,
        ("bench/run.py", "scripts/prove_guards.py"): False,
        (".github/workflows/guards.yml",): False,
        ("scripts/guard_costs.json",): True,
        ("plugin/src/main/kotlin/A.kt", "scripts/guard_costs.json"): True,
        (".github/guard_shards.py",): False,
        ("bench/checkout.py",): False,
        # Documents alone: only the guards on one, or whose suite reads one, can be affected.
        ("README.md",): True,
        ("docs/reference.md", "llms.txt"): True,
        ("docs/reference.md", "bench/run.py"): False,
        ("docs/reference.md", ".github/ci.py"): False,
        ("docs/tool.py",): False,
        ("CHANGELOG.md",): False,
        (".github/ci.py",): False,
        (".github/central-mirror.init.gradle",): False,
        ("maven/src/main/kotlin/A.kt",): True,
        ("plugin/src/main/kotlin/A.kt", "plugin/src/test/kotlin/ATest.kt", "README.md"): True,
        ("plugin/src/main/kotlin/A.kt", "bench/run.py"): True,
        ("plugin/src/main/kotlin/A.kt", "scripts/prove_guards.py"): False,
        ("plugin/src/main/kotlin/A.kt", ".github/workflows/guards.yml"): False,
        ("plugin/src/main/kotlin/A.kt", ".github/ci.py"): False,
        ("plugin/src/test/kotlin/A.kt", "bench/run.py"): False,
        (): False,
        ("",): False,
    }
    for paths, expected in cases.items():
        if ci.narrows_guards(list(paths)) != expected:
            problems += fail(f"narrows_guards({list(paths)}) should be {expected}")
    # An edit to the harness's catalog alone is data; any other keeps it machinery.
    for paths, catalog, expected in (
            (("plugin/src/main/kotlin/A.kt", "scripts/prove_guards.py"), True, True),
            (("plugin/src/main/kotlin/A.kt", "scripts/prove_guards.py", "scripts/guard_costs.json"), True, True),
            (("plugin/src/main/kotlin/A.kt", "scripts/prove_guards.py", "scripts/guard_costs.py"), True, False),
            (("plugin/src/main/kotlin/A.kt", ".github/workflows/guards.yml"), True, False)):
        if ci.narrows_guards(list(paths), catalog) != expected:
            problems += fail(f"narrows_guards({list(paths)}, catalog_only={catalog}) should be {expected}")
    harness = ("TARGET = 'a.kt'\nMUTATIONS = [('g', TARGET, 'x', 'y'), ('h', OTHER, 'p', 'q')]\n"
               "def run(guard):\n    return guard\n")
    for edited, same in (
            (harness.replace("('g', TARGET, 'x', 'y')", "('g', TARGET, 'x', 'y'), ('i', TARGET, 'r', 's')"), True),
            (harness.replace("TARGET = 'a.kt'", "TARGET = 'b.kt'\nOTHER: str = 'c' + 'd.kt'"), True),
            (harness + "# a comment\n", True),
            (harness.replace("return guard", "return None"), False),
            (harness + "workers = 4\n", False),
            (harness + "A, b = 1, 2\n", False),
            (harness.replace("TARGET = 'a.kt'", "TARGET = 'a.kt'\nFUNCTIONAL_FILTER = '*Test'"), False),
            (harness.replace("TARGET = 'a.kt'", "TARGET = 'a.kt'\nJOBS = 4"), False),
            (harness.replace("TARGET = 'a.kt'", "TARGET = 'a.kt'\nSUITE_TESTS = {'unit': ('a/',)}"), False)):
        if (ci.harness_code(harness) == ci.harness_code(edited)) != same:
            problems += fail(f"harness_code: an edit {'to the catalog alone' if same else 'to the code'} "
                             f"was taken for {'code' if same else 'the catalog'}:\n{edited}")
    if ci.catalog_only("no-such-base", "no-such-head"):
        problems += fail("catalog_only on refs git cannot read did not keep the harness machinery")
    # Read from git at the merge base and the head: a catalog edit narrows, a code edit does not.
    import tempfile
    with tempfile.TemporaryDirectory() as repo:
        def commit(text):
            os.makedirs(os.path.join(repo, "scripts"), exist_ok=True)
            with open(os.path.join(repo, ci.GUARD_HARNESS), "w", encoding="utf-8") as handle:
                handle.write(text)
            subprocess.run(["git", "add", "-A"], cwd=repo, check=True, capture_output=True)
            subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "c"],
                           cwd=repo, check=True, capture_output=True)
            return subprocess.run(["git", "rev-parse", "HEAD"], cwd=repo, check=True,
                                  capture_output=True, text=True).stdout.strip()
        subprocess.run(["git", "init", "-q"], cwd=repo, check=True, capture_output=True)
        base = commit(harness)
        catalog = commit(harness.replace("('g', TARGET, 'x', 'y')", "('g', TARGET, 'x', 'y'), ('i', TARGET, 'r', 's')"))
        code = commit(harness.replace("return guard", "return None"))
        if not ci.catalog_only(base, catalog, cwd=repo):
            problems += fail("catalog_only took an edit to the catalog alone for code")
        if ci.catalog_only(base, code, cwd=repo):
            problems += fail("catalog_only took an edit to the harness's code for the catalog")
    # A module the harness imports from the repository is machinery too, or a change to it would
    # narrow its own proof to nothing.
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    for script in ("scripts/prove_guards.py", "scripts/guard_costs.py", ".github/guard_shards.py"):
        with open(os.path.join(root, script), encoding="utf-8") as handle:
            imported = re.findall(r"^(?:import|from) (\w+)", handle.read(), re.M)
        for module in imported:
            for directory in ("bench", "scripts", ".github"):
                path = f"{directory}/{module}.py"
                if os.path.exists(os.path.join(root, path)) and path not in ci.GUARD_MACHINERY:
                    problems += fail(f"{script} imports {path}, which GUARD_MACHINERY leaves out")
    for command in ("narrows-guards", "documents-only"):
        printed = io.StringIO()
        with contextlib.redirect_stdout(printed):
            ci.main([command, "no-such-base", "no-such-head"])
        if printed.getvalue().strip() != "false":
            problems += fail(f"{command} on refs git cannot read did not keep fast mode")
    with open(os.path.join(WORKFLOWS, "guards.yml"), encoding="utf-8") as handle:
        text = handle.read()
    changes, shard, check = (_job_block(text, job) or "" for job in ("changes", "fast-shard", "fast"))
    narrow = re.search(r"      - id: narrow\n((?:        .*\n|\n)*)", changes)
    if not narrow or "continue-on-error: true" not in narrow.group(1):
        problems += fail("guards.yml: a failed narrowing step does not fall back to fast mode on 24 shards")
    elif 'base_ci.py" narrows-guards' not in narrow.group(1):
        problems += fail("guards.yml: the narrowing step does not ask ci.py narrows-guards")
    elif 'git show "$BASE:.github/ci.py"' not in narrow.group(1) or "python3 .github/ci.py narrows-guards" in narrow.group(1):
        problems += fail("guards.yml: the narrowing step asks the pull request's own ci.py, which may narrow itself")
    elif 'documents=$(python3 "$RUNNER_TEMP/base_ci.py" documents-only "$BASE" "$HEAD" || echo false)' not in narrow.group(1):
        problems += fail("guards.yml: whether the benchmark's tests run is not the base's ci.py's answer")
    if not re.search(r"      - (?:name: [^\n]+\n        )?if: needs\.changes\.outputs\.narrow != 'true'\n        run: python3 scripts/prove_guards\.py --mode fast",
                     shard):
        problems += fail("guards.yml: fast mode is not skipped on a narrowed pull request, or skipped on any other")
    if "      documents: ${{ steps.narrow.outputs.documents }}\n" not in changes:
        problems += fail("guards.yml: the changes job does not hand on whether only documents changed")
    if check.count("if: always() && needs.changes.outputs.narrow == 'true' && needs.changes.outputs.documents != 'true'\n") != 2:
        problems += fail("guards.yml: the benchmark's tests and their JDK do not run on one condition")
    if ('if [ "$since" = "$SHA" ] || [ "$(python3 .github/ci.py needs-checks "$since" "$SHA")" = false ]; then\n'
            not in changes):
        problems += fail("guards.yml: the daily run stands down on another answer than needs-checks, which knows every document a guard's suite reads")
    if "needs.changes.outputs.fast_shards != '[]'" not in shard.split("\n    steps:", 1)[0]:
        problems += fail("guards.yml: a narrowed pull request whose change selects no guard still starts a shard")
    if "!(needs.changes.outputs.narrow == 'true' && needs.changes.outputs.fast_shards == '[]')" not in check:
        problems += fail("guards.yml: the check fails on the skipped shards of a change that selects no guard")
    bench = re.search(r"      - name: the benchmark's tests pass\n((?:        .*\n)*)", check)
    if not bench or ("if: always() && needs.changes.outputs.narrow == 'true' && needs.changes.outputs.documents != 'true'\n"
                     not in bench.group(1)) \
            or "for test in bench/test_*.py" not in bench.group(1):
        problems += fail("guards.yml: a narrowed pull request does not run the benchmark's tests")
    elif check.index("the benchmark's tests pass") > check.index("download-artifact@"):
        problems += fail("guards.yml: the benchmark's tests run after the check wrote into the checkout")
    return problems


def case_a_change_to_product_sources_is_known_as_one():
    """A change to the shipped sources runs every guard when it cannot narrow to its own (it touches
    the guard machinery, or the selection failed), so an unknown change is one."""
    problems = 0
    cases = {
        ("plugin/src/main/kotlin/A.kt",): True,
        ("README.md", "agent/src/main/java/A.java"): True,
        ("core/src/main/kotlin/A.kt",): True,
        ("maven/src/main/kotlin/A.kt",): True,
        ("mcp/src/main/java/A.java",): True,
        ("agent/src/test/kotlin/ATest.kt", "bench/run.py"): False,
        ("plugin/build.gradle.kts",): False,
        (): True,
        ("",): True,
    }
    for paths, expected in cases.items():
        if ci.touches_product(list(paths)) != expected:
            problems += fail(f"touches_product({list(paths)}) should be {expected}")
    return problems


def case_the_guard_workflows_are_read_only_and_cover_every_pull_request():
    """A pull request cannot rewrite the harness that judges it, and none goes unguarded."""
    problems = 0
    with open(os.path.join(WORKFLOWS, "guards.yml"), encoding="utf-8") as handle:
        guards = handle.read()
    with open(os.path.join(WORKFLOWS, "guard-table.yml"), encoding="utf-8") as handle:
        table = handle.read()
    for name, text in (("guards.yml", guards), ("guard-table.yml", table)):
        if re.search(r"^\s*pull_request_target:", text, re.M):
            problems += fail(f"{name}: runs a pull request's code with the base branch's token")
        if "permissions:\n  contents: read" not in text:
            problems += fail(f"{name}: its token is not read-only")
        if "secrets." in text:
            problems += fail(f"{name}: uses a secret")
    for needle, why in (
        ("  workflow_dispatch:", "it cannot be dispatched before a release"),
        ("--mode fast", "it does not run fast mode"),
        ("--changed", "it does not run the guards the change can affect"),
        ("--mode full", "it does not run full mode"),
        ("touches-product", "full mode is not chosen by the product sources"),
        ("needs.changes.outputs.product != 'false' && needs.changes.outputs.narrow != 'true'",
         "full mode runs on a pull request unless it surely leaves the product alone or narrowed"),
        ("needs.changes.outputs.product != 'true' || needs.changes.outputs.narrow == 'true'",
         "a narrowed product pull request does not run its own guards"),
        ("needs.changes.outputs.product != 'true'", "fast mode is not skipped when full mode runs"),
        ("    timeout-minutes: ", "a job has no time bound"),
    ):
        if needle not in guards:
            problems += fail(f"guards.yml: {why}")
    for needle, why in (
        ("--against", "it does not compare the guard table with the base branch"),
        ("test_prove_guards.py", "it does not check every anchor"),
        ("labeled", "a maintainer's approval does not re-run it"),
        ("weakens-guards", "no label approves a weakened guard"),
        ("""          elif gh api "repos/$REPO/pulls/$PR" --jq '.labels[].name' | grep -qx weakens-guards; then\n"""
         """            echo "::notice::""", "a weakened guard passes without asking for the label when it runs"),
    ):
        if needle not in table:
            problems += fail(f"guard-table.yml: {why}")
    if "github.event.pull_request.labels" in table:
        problems += fail("guard-table.yml: it reads the labels the starting event carried, which a re-run "
                         "after the label changes still sees")
    return problems


def case_every_verify_job_waits_for_the_change_and_runs_unless_told_not_to():
    """On a pull request verify always starts, and each job runs unless `changes` said `false`: a
    trigger path filter would leave required checks waiting, and a job running only on `true` would
    be skipped, as passing, when the detector failed."""
    problems = 0
    with open(os.path.join(WORKFLOWS, "verify.yml"), encoding="utf-8") as handle:
        text = handle.read()
    trigger = text.split("\njobs:\n", 1)[0]
    if re.search(r"\n  pull_request:\n(    [^\n]*\n)*    paths", trigger):
        problems += fail("verify's pull_request trigger has a path filter: required checks would wait forever")
    # Retargeted to main, a pull request into another branch would bring its skipped checks along.
    if not re.search(r"\n  pull_request:\n    branches: \[main\]\n", trigger):
        problems += fail("verify runs on pull requests into any branch, not only main")
    jobs = re.split(r"\n  (?=[\w-]+:\n)", text.split("\njobs:\n", 1)[1])
    for job in jobs:
        header = re.match(r"\s*([\w-]+):\n", job)
        if not header or header.group(1) == "changes":
            continue
        name = header.group(1)
        needs = re.search(r"\n    needs: ([^\n]+)", job)
        condition = re.search(r"\n    if: ([^\n]+)", job)
        if not needs or "changes" not in needs.group(1):
            problems += fail(f"{name}: does not wait for the changes job")
        if not condition or not re.search(r"needs\.changes\.outputs\.(code|unit|maven|gradle) != 'false'",
                                          condition.group(1)):
            problems += fail(f"{name}: does not run unless the changes job said false")
    return problems


def case_a_code_file_moved_into_docs_still_needs_the_checks():
    """With renames detected, the move is listed under its new name only and passes as docs."""
    import subprocess

    with tempfile.TemporaryDirectory() as root:
        def git(*args):
            subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@e", *args], cwd=root,
                           check=True, capture_output=True)

        git("init", "-q")
        os.makedirs(os.path.join(root, "src"))
        with open(os.path.join(root, "src", "Alpha.java"), "w", encoding="utf-8") as handle:
            handle.write("class Alpha { int twice(int n) { return n * 2; } }\n" * 20)
        git("add", ".")
        git("commit", "-q", "-m", "base")
        os.makedirs(os.path.join(root, "docs"))
        git("mv", "src/Alpha.java", "docs/Alpha.java")
        git("commit", "-q", "-m", "moved")
        paths = ci.changed_paths("HEAD~1", "HEAD", cwd=root)
    if not paths or "src/Alpha.java" not in paths:
        return fail(f"the moved file's old path is not among the changes: {paths}")
    return 0 if ci.needs_checks(paths) else fail("a code file moved into docs/ passed as a docs-only change")


CHANGELOG_PREAMBLE = "# Changelog\n\nEvery release entry states what it does to a coverage map.\n\n"
CHANGELOG_LINKS = ("[Unreleased]: https://example.org/compare/v0.2.0...HEAD\n"
                   "[0.2.0]: https://example.org/compare/v0.1.0...v0.2.0\n")
# The changelog before 0.3.0's entry: Unreleased had no Fixed of its own, so a hunk appended to the
# next Fixed down landed in 0.2.0's.
CHANGELOG_BEFORE_ENTRY = (CHANGELOG_PREAMBLE
                          + "## [Unreleased]\n\n### Added\n\n- A new option. Map: left alone.\n\n"
                          + "### Changed\n\n- A changed default. Map: left alone.\n\n"
                          + "## [0.2.0] - 1999-10-13\n\n### Fixed\n\n- An older fix. Map: left alone.\n\n"
                          + CHANGELOG_LINKS)
MISPLACED = "- A recording build hashes ignored files once. Map: left alone."


def _changelog_problems(before, after, subdirectory=""):
    """The rule's verdict on a change of CHANGELOG.md from `before` to `after`, read through git
    from `subdirectory` of the repository."""
    with tempfile.TemporaryDirectory() as root:
        def git(*args):
            subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@e", *args], cwd=root,
                           check=True, capture_output=True)

        git("init", "-q")
        os.makedirs(os.path.join(root, subdirectory), exist_ok=True)
        for text, message in ((before, "base"), (after, "head")):
            with open(os.path.join(root, "CHANGELOG.md"), "w", encoding="utf-8", newline="") as handle:
                handle.write(text)
            git("add", ".")
            git("commit", "-q", "--allow-empty", "-m", message)
        change = ci.changelog_change("HEAD~1", "HEAD", cwd=os.path.join(root, subdirectory))
    if change is None:
        return None
    return ci.changelog_problems(*change)


def case_a_line_added_under_a_released_version_fails_naming_it():
    """A line that lands under a version already released ships as a change to that version."""
    after = CHANGELOG_BEFORE_ENTRY.replace("- An older fix. Map: left alone.\n",
                                           f"- An older fix. Map: left alone.\n{MISPLACED}\n")
    problems = _changelog_problems(CHANGELOG_BEFORE_ENTRY, after)
    if problems is None:
        return fail("git could not read a two-commit change")
    if len(problems) != 1:
        return fail(f"a line added under 0.2.0 should be one problem, got {problems}")
    missing = [part for part in (MISPLACED, "[0.2.0]", "changelog.d/", ":20:") if part not in problems[0]]
    return fail(f"the problem does not name {missing}: {problems[0]}") if missing else 0


def case_a_release_entry_passes():
    """A minor's entry renames Unreleased to its version, adds lines to it and repairs older ones."""
    after = (CHANGELOG_PREAMBLE
             + "## [Unreleased]\n\n## [0.3.0] - 1999-10-22\n\n**Your map:** left alone.\n\n"
             + "### Added\n\n- A new option. Map: left alone.\n\n"
             + "### Changed\n\n- A changed default. Map: left alone.\n- Benchmarks: a new figure.\n\n"
             + "## [0.2.0] - 1999-10-13\n\n### Fixed\n\n\n"
             + CHANGELOG_LINKS + "[0.3.0]: https://example.org/compare/v0.2.0...v0.3.0\n")
    before = CHANGELOG_BEFORE_ENTRY.replace("- An older fix. Map: left alone.\n", f"{MISPLACED}\n")
    problems = _changelog_problems(before, after)
    return fail(f"a release entry was refused: {problems}") if problems else 0


def case_a_line_added_under_unreleased_fails_pointing_at_the_fragments():
    """Lines two open pull requests each add under Unreleased conflict; an entry goes into a
    fragment, so an entry, a section heading or an edited entry under Unreleased is refused."""
    problems = 0
    for after, what in (
            (CHANGELOG_BEFORE_ENTRY.replace("## [0.2.0]", f"### Fixed\n\n{MISPLACED}\n\n## [0.2.0]"),
             "a new section with an entry"),
            (CHANGELOG_BEFORE_ENTRY.replace("- A new option. Map: left alone.\n",
                                            f"- A new option. Map: left alone.\n{MISPLACED}\n"),
             "an entry appended to a section"),
            (CHANGELOG_BEFORE_ENTRY.replace("- A new option.", "- A newer option."), "an edited entry")):
        found = _changelog_problems(CHANGELOG_BEFORE_ENTRY, after)
        if not found or not all("## [Unreleased]" in p and "changelog.d/" in p for p in found):
            problems += fail(f"{what} under Unreleased should be refused, pointing at changelog.d/, got {found}")
    return problems


def case_a_patch_section_taking_an_earlier_unreleased_section_passes():
    """Moving Unreleased's first section into a patch's can make git show the shorter section left
    behind as removed and added again; those lines are not new."""
    added = "### Added\n\n" + "".join(f"- Option {n}. Map: left alone.\n" for n in range(4)) + "\n"
    before = CHANGELOG_BEFORE_ENTRY.replace("### Added\n\n- A new option. Map: left alone.\n\n", added)
    after = before.replace(added, "").replace("## [0.2.0]", f"## [0.2.1] - 1999-10-20\n\n{added}## [0.2.0]")
    problems = _changelog_problems(before, after)
    if problems:
        return fail(f"a patch section taking Unreleased's first section was refused: {problems}")
    duplicated = CHANGELOG_BEFORE_ENTRY.replace("- A changed default. Map: left alone.\n",
                                                "- A changed default. Map: left alone.\n" * 2)
    problems = _changelog_problems(CHANGELOG_BEFORE_ENTRY, duplicated)
    return 0 if len(problems) == 1 else fail(f"a second copy of an Unreleased line should be one problem, got {problems}")


def case_a_release_commit_made_by_the_join_passes():
    """Release step 7 joins the fragments and renames Unreleased to the version in one change, with a
    fresh Unreleased heading above it: every entry it adds lands under the new version."""
    joined = ci.join_fragments(CHANGELOG_BEFORE_ENTRY, [FRAGMENT, "### Added\n\n- Another option.\n"])
    after = joined.replace("## [Unreleased]\n", "## [Unreleased]\n\n## [0.3.0] - 1999-10-22\n\n"
                                                 "**Your map:** left alone.\n")
    problems = _changelog_problems(CHANGELOG_BEFORE_ENTRY, after)
    return fail(f"a release commit made by the join was refused: {problems}") if problems else 0


def case_a_patch_section_passes():
    """A patch adds its own section below Unreleased and takes its fixes out of Unreleased."""
    after = CHANGELOG_BEFORE_ENTRY.replace(
        "### Changed\n\n- A changed default. Map: left alone.\n\n",
        "## [0.2.1] - 1999-10-20\n\n### Fixed\n\n- A changed default. Map: left alone.\n\n")
    problems = _changelog_problems(CHANGELOG_BEFORE_ENTRY, after)
    return fail(f"a patch section was refused: {problems}") if problems else 0


def case_a_redated_release_fails():
    after = CHANGELOG_BEFORE_ENTRY.replace("## [0.2.0] - 1999-10-13", "## [0.2.0] - 1999-10-14")
    problems = _changelog_problems(CHANGELOG_BEFORE_ENTRY, after)
    if problems is None or len(problems) != 1 or "[0.2.0]" not in problems[0]:
        return fail(f"a redated release heading should be one problem naming 0.2.0, got {problems}")
    return 0


def case_a_release_renamed_to_a_new_version_fails():
    """The renamed heading opens a section of its own, so only the lost version can name it."""
    after = CHANGELOG_BEFORE_ENTRY.replace("## [0.2.0] - 1999-10-13", "## [0.2.1] - 1999-10-13")
    problems = _changelog_problems(CHANGELOG_BEFORE_ENTRY, after)
    if problems is None or len(problems) != 1 or "[0.2.0]" not in problems[0]:
        return fail(f"a released heading renamed to a new version should be one problem naming 0.2.0, "
                    f"got {problems}")
    return 0


def case_a_line_under_a_released_version_fails_whatever_breaks_lines_above_it():
    """Git breaks lines at a newline only; a separator or carriage return above must not shift
    which line the check reads."""
    problems = 0
    for separator in (" ", "\x0c", "\r"):
        before = CHANGELOG_BEFORE_ENTRY.replace("- An older fix.", f"- An{separator}older fix.")
        after = before.replace(f"- An{separator}older fix. Map: left alone.\n",
                               f"- An{separator}older fix. Map: left alone.\n{MISPLACED}\n")
        found = _changelog_problems(before, after)
        if found is None or len(found) != 1 or MISPLACED not in found[0]:
            problems += fail(f"a line under 0.2.0 below a {separator!r} should be one problem, got {found}")
    return problems


def case_the_changelog_check_reads_the_root_changelog_from_a_subdirectory():
    after = CHANGELOG_BEFORE_ENTRY.replace("- An older fix. Map: left alone.\n",
                                           f"- An older fix. Map: left alone.\n{MISPLACED}\n")
    problems = _changelog_problems(CHANGELOG_BEFORE_ENTRY, after, subdirectory=".github")
    if problems is None or len(problems) != 1:
        return fail(f"run from .github/, a line under 0.2.0 should be one problem, got {problems}")
    return 0


def case_preamble_link_and_blank_lines_pass():
    after = (CHANGELOG_BEFORE_ENTRY.replace("Every release entry", "Every release entry, patches too,")
             .replace("- An older fix. Map: left alone.\n", "- An older fix. Map: left alone.\n\n")
             + "[0.1.0]: https://example.org/releases/tag/v0.1.0\n")
    problems = _changelog_problems(CHANGELOG_BEFORE_ENTRY, after)
    return fail(f"a preamble edit, a link or a blank line was refused: {problems}") if problems else 0


def case_a_changelog_git_cannot_read_fails_the_check():
    """Silence would pass the check; a revision git cannot resolve must fail it, saying so."""
    import contextlib
    import io

    with tempfile.TemporaryDirectory() as root:
        subprocess.run(["git", "init", "-q"], cwd=root, check=True, capture_output=True)
        out = io.StringIO()
        cwd = os.getcwd()
        os.chdir(root)
        try:
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
                code = ci.main(["changelog", "HEAD~1", "HEAD"])
        finally:
            os.chdir(cwd)
    if code == 0:
        return fail("an unreadable change passed the changelog check")
    return 0 if "git" in out.getvalue() else fail(f"the failure does not say git failed: {out.getvalue()!r}")


def changelog_workflow_problems(text):
    """What would let a misplaced changelog line merge unchecked, or let the check do harm."""
    problems = []
    pull_request = re.search(r"^  pull_request:\n((?:    [^\n]*\n)*)", text, re.M)
    if not pull_request or "branches: [main]" not in pull_request.group(1):
        problems.append("it does not run on pull requests into main")
    elif "paths" in pull_request.group(1):
        problems.append("a path filter leaves the required check waiting on pull requests it skips")
    if not re.search(r"^  push:\n    branches: \[main\]\n", text, re.M):
        problems.append("it does not judge what lands on main")
    if "permissions:\n  contents: read" not in text:
        problems.append("its token is not read-only")
    if "secrets." in text:
        problems.append("it uses a secret")
    if "fetch-depth: 0" not in text:
        problems.append("a shallow checkout has no merge base to compare with")
    if "    timeout-minutes: " not in text:
        problems.append("the job has no time bound")
    if "ci.py changelog" not in text:
        problems.append("no step runs the changelog check")
    if "ci.py reverts" not in text:
        problems.append("no step runs the reverted main change check")
    elif "labels.*.name, 'reverts-main')" not in text or "unlabeled" not in text:
        problems.append("the reverts-main label neither skips nor re-decides the reverted main change check")
    return problems


def case_the_changelog_check_runs_on_every_pull_request_and_push_to_main():
    with open(os.path.join(WORKFLOWS, "changelog.yml"), encoding="utf-8") as handle:
        text = handle.read()
    return sum(fail(f"changelog.yml: {problem}") for problem in changelog_workflow_problems(text))


def case_a_changelog_workflow_that_skips_or_stops_checking_is_reported():
    with open(os.path.join(WORKFLOWS, "changelog.yml"), encoding="utf-8") as handle:
        text = handle.read()
    problems = 0
    for edited, expected in (
        (text.replace("    branches: [main]\n  push:", "    branches: [main]\n    paths: ['CHANGELOG.md']\n  push:"),
         "a path filter"),
        (text.replace("ci.py changelog", "ci.py needs-checks"), "no step runs the changelog check"),
        (text.replace("ci.py reverts", "ci.py needs-checks"), "no step runs the reverted main change check"),
        (text.replace(", labeled, unlabeled]", "]"), "the reverts-main label neither skips"),
    ):
        if edited == text:
            problems += fail(f"the fixture edit for {expected!r} no longer applies to changelog.yml")
        elif not any(expected in problem for problem in changelog_workflow_problems(edited)):
            problems += fail(f"an edited changelog.yml was not reported for {expected!r}")
    return problems


def _reverts_check(squash_onto_main, release=False, joined=True, edit_shared=False, changelog=None,
                   began=""):
    """`ci.py reverts`' exit code and output for a branch begun at A while main moved to B, which
    changes `shared.txt` and adds `added.txt` and a fragment. The branch edits `own.txt`, then is
    squashed onto main with `git reset --soft`, keeping A's index, or rebased onto it. A release
    branch also deletes B's fragment and changes the changelog, with the fragment's entry in it when
    `joined`, or with the text `changelog`, main's being `began` from the start; `edit_shared` has the branch edit another line of
    `shared.txt` too."""
    with tempfile.TemporaryDirectory() as root:
        def git(*args):
            return subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@e", *args], cwd=root,
                                  check=True, capture_output=True, text=True).stdout.strip()

        def write(path, text):
            os.makedirs(os.path.dirname(os.path.join(root, path)) or root, exist_ok=True)
            with open(os.path.join(root, path), "w", encoding="utf-8") as handle:
                handle.write(text)

        git("init", "-q", "-b", "main")
        for path in ("shared.txt", "own.txt", "CHANGELOG.md"):
            write(path, f"{path} at A\n" + "".join(f"line {n}\n" for n in range(8)))
        if began:
            write("CHANGELOG.md", began)
        git("add", "-A")
        git("commit", "-q", "-m", "A")
        git("checkout", "-q", "-b", "task")
        git("checkout", "-q", "main")
        write("shared.txt", "shared.txt at B\n" + "".join(f"line {n}\n" for n in range(8)))
        write("added.txt", "added at B\n")
        write("changelog.d/b.md", FRAGMENT)
        git("add", "-A")
        git("commit", "-q", "-m", "B")
        b = git("rev-parse", "HEAD")
        git("checkout", "-q", "task")
        if not squash_onto_main:
            git("rebase", "-q", "main")
        write("own.txt", "own.txt on the branch\n")
        if edit_shared:
            with open(os.path.join(root, "shared.txt"), encoding="utf-8") as handle:
                shared = handle.read()
            write("shared.txt", shared.replace("line 7\n", "line 7 on the branch\n"))
        if release:
            # A squashed branch never had it: its older index leaves it out.
            shutil.rmtree(os.path.join(root, "changelog.d"), ignore_errors=True)
            write("CHANGELOG.md", changelog or (FRAGMENT if joined else "joined\n"))
        git("add", "-A")
        git("commit", "-q", "-m", "work")
        if squash_onto_main:
            git("reset", "-q", "--soft", "main")
            git("commit", "-q", "-m", "squashed")
        out = io.StringIO()
        cwd = os.getcwd()
        os.chdir(root)
        try:
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
                code = ci.main(["reverts", b, "HEAD"])
        finally:
            os.chdir(cwd)
    return code, out.getvalue(), b[:7]


def case_a_squash_onto_a_moved_main_that_undoes_its_change_fails():
    """A branch squashed with `git reset --soft` onto a main that moved commits its older copies of
    main's newer files; a branch rebased the usual way carries only its own change."""
    problems = 0
    code, out, b = _reverts_check(squash_onto_main=True)
    for path in ("shared.txt", "added.txt", "changelog.d/b.md"):
        if f"{path}: sets main back to its state before {b}" not in out:
            problems += fail(f"the squash's undoing of {path} in {b} was not reported: {out!r}")
    if "own.txt" in out or code == 0:
        problems += fail(f"the squash should fail on main's files alone, got {code}: {out!r}")
    code, out, _ = _reverts_check(squash_onto_main=False)
    if code != 0:
        problems += fail(f"a rebased branch with its own change failed: {out!r}")
    code, out, _ = _reverts_check(squash_onto_main=False, release=True)
    if code != 0:
        problems += fail(f"a release joining the fragments failed: {out!r}")
    code, out, b = _reverts_check(squash_onto_main=False, release=True, joined=False)
    if f"changelog.d/b.md: sets main back to its state before {b}" not in out:
        problems += fail(f"a release that drops a fragment's entry should fail on it: {out!r}")
    code, out, _ = _reverts_check(squash_onto_main=False, edit_shared=True)
    if code != 0:
        problems += fail(f"a rebased branch editing a file main changed failed: {out!r}")
    return problems


def case_a_release_may_wrap_an_entry_again_and_is_warned_of_one_it_rewrote():
    """The check once compared an entry's first line, so a release that wrapped it again was red."""
    problems = 0
    version = "## [1.2.0]\n\n### Fixed\n\n"
    wrapped = "- A recording build hashes\n  ignored files once. Map: left\n  alone.\n"
    entry = "- A recording build hashes ignored files once. Map: left alone."
    for what, changelog, squash, red, warned in (
        ("wrapped again in a release", version + wrapped, False, False, False),
        ("wrapped again without a release", wrapped, False, False, False),
        ("left out of a release", version + "- Another.\n", False, False, True),
        ("with its second line left out", version + "- A recording build hashes ignored files once.\n", False, False, True),
        ("with its second line left out, without a release", "- A recording build hashes ignored files once.\n", False, True, False),
        ("left out under an older heading alone", "## [Unreleased]\n\n- Another.\n", False, True, False),
        # The release also carries the older shared.txt.
        ("joined by a release that restores a file", version + wrapped, True, True, False),
    ):
        code, out, b = _reverts_check(squash, release=True, changelog=changelog)
        if (code != 0) is not red or ("::warning" in out) is not warned or (warned and entry not in out):
            problems += fail(f"an entry {what}: exit {code}, {out!r}")
        if warned and "::warning title=changelog entry not found as written::changelog.d/b.md: " not in out:
            problems += fail(f"an entry {what}: the warning names no fragment: {out!r}")
        if squash and (f"shared.txt: sets main back to its state before {b}" not in out or "changelog.d/b.md" in out):
            problems += fail(f"an entry {what}: {out!r}")
    # A per cent sign starts an escape in a workflow command.
    with unittest.mock.patch.dict(globals(), FRAGMENT="### Fixed\n\n- A run is 10%0A faster.\n"):
        _, out, _ = _reverts_check(False, release=True, changelog=version + "- Another.\n")
    if "A run is 10%250A faster." not in out:
        problems += fail(f"an entry with a per cent sign was printed as {out!r}")
    return problems


def case_an_entry_lost_beside_an_older_release_is_no_release():
    """A changelog always has version headings: only one the change adds makes it a release."""
    older = "## [Unreleased]\n\n## [1.1.0]\n\n- Older.\n"
    code, out, b = _reverts_check(False, release=True, changelog=older + "- Edited.\n", began=older)
    if code == 0 or "::warning" in out or f"changelog.d/b.md: sets main back to its state before {b}" not in out:
        return fail(f"an entry lost beside an older release: exit {code}, {out!r}")
    return 0


def case_a_release_that_drops_a_commit_with_its_fragment_fails_on_both():
    """An older index leaves out a merged commit's new files and its fragment. Reading the fragment as
    an entry in other words hid the files too."""
    with tempfile.TemporaryDirectory() as root:
        def commit(message, **files):
            for name, text in files.items():
                path = os.path.join(root, name.replace("__", "/"))
                os.makedirs(os.path.dirname(path), exist_ok=True)
                with open(path, "w", encoding="utf-8") as handle:
                    handle.write(text)
            for command in (["add", "-A"], ["commit", "-q", "-m", message]):
                subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@e", *command], cwd=root, check=True, capture_output=True)

        subprocess.run(["git", "init", "-q", "-b", "main"], cwd=root, check=True, capture_output=True)
        commit("A", **{"CHANGELOG.md": "## [Unreleased]\n"})
        commit("B", **{"changelog.d__b.md": FRAGMENT})
        commit("C", **{"new.txt": "new\n", "changelog.d__c.md": FRAGMENT.replace("A recording", "Another recording")})
        shutil.rmtree(os.path.join(root, "changelog.d"))
        os.remove(os.path.join(root, "new.txt"))
        commit("release", **{"CHANGELOG.md": "## [Unreleased]\n\n## [1.2.0]\n\n- In other words.\n"})
        reworded = []
        found = ci.reverted_main_changes("HEAD~1", "HEAD", cwd=root, reworded=reworded)
    if [path for path, _ in found] != ["changelog.d/c.md", "new.txt"] or [path for path, _ in reworded] != ["changelog.d/b.md"]:
        return fail(f"a dropped commit gave {found}, and as reworded {reworded}")
    return 0


def case_a_deletion_or_an_older_state_outside_the_window_passes():
    """Deleting or renaming a file undoes only the commit that added it, which is no revert; setting a
    file back counts only against a commit inside the window."""
    with tempfile.TemporaryDirectory() as root:
        def git(*args):
            return subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@e", *args], cwd=root,
                                  check=True, capture_output=True, text=True).stdout.strip()

        def commit(message, **files):
            for name, text in files.items():
                with open(os.path.join(root, name), "w", encoding="utf-8") as handle:
                    handle.write(text)
            git("add", "-A")
            git("commit", "-q", "-m", message)

        git("init", "-q", "-b", "main")
        commit("A", **{"kept.txt": "first\n"})
        commit("B", **{"kept.txt": "second\n", "added.txt": "added\n", "moved.txt": "moved\n"})
        commit("C", **{"other.txt": "other\n"})
        git("rm", "-q", "added.txt")
        git("mv", "moved.txt", "renamed.txt")
        commit("delete, rename, set back", **{"kept.txt": "first\n"})
        outside = ci.reverted_main_changes("HEAD~1", "HEAD", cwd=root, depth=1)
        inside = ci.reverted_main_changes("HEAD~1", "HEAD", cwd=root, depth=2)
        unread = ci.reverted_main_changes("HEAD~1", "no-such-revision", cwd=root, depth=1)
    problems = 0
    if outside != []:
        problems += fail(f"a deletion, a rename and a state older than the window were reported: {outside}")
    if inside is None or sorted(path for path, _ in inside) != ["added.txt", "kept.txt", "moved.txt"]:
        problems += fail(f"setting kept.txt back to before B, inside the window, should report B's paths: {inside}")
    if unread is not None:
        problems += fail(f"a revision git cannot resolve should read as unknown, got {unread}")
    return problems


def case_a_reverts_check_git_cannot_read_fails_the_check():
    with tempfile.TemporaryDirectory() as root:
        subprocess.run(["git", "init", "-q"], cwd=root, check=True, capture_output=True)
        out = io.StringIO()
        cwd = os.getcwd()
        os.chdir(root)
        try:
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
                code = ci.main(["reverts", "HEAD~1", "HEAD"])
        finally:
            os.chdir(cwd)
    if code == 0:
        return fail("an unreadable change passed the reverts check")
    return 0 if "git could not compare" in out.getvalue() else fail(f"the failure does not say git failed: {out.getvalue()!r}")


FRAGMENT = "### Fixed\n\n- A recording build hashes ignored files once.\n  Map: left alone.\n"


def case_a_fragment_in_the_changelogs_own_shape_passes():
    problems = 0
    for path, text in (("changelog.d/a-fix.md", FRAGMENT),
                       ("changelog.d/two.md", "### Added\n\n- An option.\n\n### Fixed\n\n- A fix.\n- Another.\n"),
                       ("changelog.d/README.md", "Anything: the directory's own note.\n")):
        found = ci.fragment_problems(path, text)
        if found:
            problems += fail(f"a valid fragment {path} was refused: {found}")
    return problems


def case_a_fragment_that_would_not_join_as_written_fails():
    """The join reads only `changelog.d/*.md` and only headings, entries and their continuations;
    anything else would vanish from the release notes or land under the wrong heading."""
    problems = 0
    for path, text, expected in (
            ("changelog.d/a.md", "- A fix with no section.\n", "under no ### section heading"),
            ("changelog.d/a.md", "### Fixes\n\n- A fix.\n", "is not one of the sections"),
            ("changelog.d/a.md", "### Known limitations\n\n- A limit.\n", "is not one of the sections"),
            ("changelog.d/a.md", "## [0.9.0]\n\n### Fixed\n\n- A fix.\n", "neither a ### section heading"),
            ("changelog.d/a.md", "### Fixed\n\nA fix as a paragraph.\n", "neither a ### section heading"),
            ("changelog.d/a.md", "### Fixed\n\n  - indented before any entry\n", "neither a ### section heading"),
            ("changelog.d/a.md", "### Fixed\n\n", "holds no entry"),
            ("changelog.d/a.md", "### Added\n\n### Fixed\n\n- A fix.\n", "### Added holds no entry"),
            ("changelog.d/a.md", "", "holds no entry"),
            ("changelog.d/a.md", FRAGMENT.replace("\n", "\r\n"), "carriage return"),
            ("changelog.d/a.md", None, "not UTF-8"),
            ("changelog.d/a.txt", FRAGMENT, "directly in changelog.d/"),
            ("changelog.d/nested/a.md", FRAGMENT, "directly in changelog.d/"),
            ("changelog.d/.md", FRAGMENT, "directly in changelog.d/")):
        found = ci.fragment_problems(path, text)
        if not any(expected in problem for problem in found):
            problems += fail(f"a fragment {path} of {text!r} should fail with {expected!r}, got {found}")
    return problems


def _fragment_check(files_before, files_after):
    """`ci.py changelog`'s verdict on a change from one set of files to another, read through git."""
    with tempfile.TemporaryDirectory() as root:
        def git(*args):
            subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@e", *args], cwd=root,
                           check=True, capture_output=True)

        git("init", "-q")
        for files, message in ((files_before, "base"), (files_after, "head")):
            for path in list(files_before) + list(files_after):
                if os.path.exists(os.path.join(root, path)):
                    os.remove(os.path.join(root, path))
            for path, text in files.items():
                os.makedirs(os.path.dirname(os.path.join(root, path)) or root, exist_ok=True)
                with open(os.path.join(root, path), "wb") as handle:
                    handle.write(text)
            git("add", "-A")
            git("commit", "-q", "--allow-empty", "-m", message)
        out = io.StringIO()
        cwd = os.getcwd()
        os.chdir(root)
        try:
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
                code = ci.main(["changelog", "HEAD~1", "HEAD"])
        finally:
            os.chdir(cwd)
    return code, out.getvalue()


def case_the_changelog_check_reads_each_fragment_a_change_adds_or_edits():
    good, bad = FRAGMENT.encode(), b"A fix with no section.\n"
    changelog = {"CHANGELOG.md": CHANGELOG_BEFORE_ENTRY.encode()}
    problems = 0
    for before, after, passes, what in (
            ({}, {"changelog.d/a.md": good}, True, "an added valid fragment"),
            ({}, {"changelog.d/a.md": bad}, False, "an added invalid fragment"),
            ({"changelog.d/a.md": good}, {"changelog.d/a.md": bad}, False, "a fragment edited invalid"),
            ({"changelog.d/a.md": bad}, {}, True, "a deleted fragment, as the release commit deletes them"),
            ({"changelog.d/a.md": bad}, {"changelog.d/a.md": bad, "README.md": b"x\n"}, True,
             "an invalid fragment the change leaves alone"),
            ({}, {"changelog.d/a.md": b"### Fixed\n\n- \xff\n"}, False, "a fragment that is not UTF-8"),
            ({}, {"changelog.d/a.yml": good}, False, "a file in changelog.d/ the join would never read")):
        code, out = _fragment_check({**changelog, **before}, {**changelog, **after})
        if (code == 0) != passes:
            problems += fail(f"the changelog check {'refused' if passes else 'passed'} {what}: {out!r}")
    return problems


HAND_APPENDED = CHANGELOG_BEFORE_ENTRY.replace(
    "### Changed\n\n- A changed default. Map: left alone.\n\n",
    "### Changed\n\n- A changed default. Map: left alone.\n- A second change.\n\n"
    "### Fixed\n\n- A recording build hashes ignored files once.\n  Map: left alone.\n- Another fix.\n\n")


def case_fragments_join_as_if_each_pull_request_had_added_its_lines_by_hand():
    """Release step 7 joins the fragments; the section it writes is today's format, so the release
    notes read as before."""
    problems = 0
    joined = ci.join_fragments(CHANGELOG_BEFORE_ENTRY, [
        FRAGMENT, "### Changed\n\n- A second change.\n", "### Fixed\n\n- Another fix.\n"])
    if joined != HAND_APPENDED:
        problems += fail(f"the joined changelog differs from the hand-appended one:\n{joined}")
    empty = CHANGELOG_BEFORE_ENTRY.replace(
        "### Added\n\n- A new option. Map: left alone.\n\n### Changed\n\n- A changed default. Map: left alone.\n\n", "")
    joined = ci.join_fragments(empty, ["### Security\n\n- S.\n", "### Added\n\n- A.\n\n### Fixed\n\n- F.\n"])
    expected = empty.replace("## [Unreleased]\n\n",
                             "## [Unreleased]\n\n### Added\n\n- A.\n\n### Fixed\n\n- F.\n\n### Security\n\n- S.\n\n")
    if joined != expected:
        problems += fail(f"sections created in an empty Unreleased are out of Keep a Changelog's order:\n{joined}")
    limited = CHANGELOG_BEFORE_ENTRY.replace("## [Unreleased]\n\n", "## [Unreleased]\n\n### Known limitations\n\n- L.\n\n")
    joined = ci.join_fragments(limited, ["### Fixed\n\n- F.\n"])
    if joined != limited.replace("## [0.2.0]", "### Fixed\n\n- F.\n\n## [0.2.0]"):
        problems += fail(f"a heading the fragments do not use did not stay first:\n{joined}")
    last = "# Changelog\n\n## [Unreleased]\n\n### Fixed\n\n- Old.\n"
    joined = ci.join_fragments(last, ["### Fixed\n\n- F.\n"])
    if joined != "# Changelog\n\n## [Unreleased]\n\n### Fixed\n\n- Old.\n- F.\n":
        problems += fail(f"an Unreleased section ending the file was joined into as {joined!r}")
    if ci.join_fragments(CHANGELOG_BEFORE_ENTRY, []) != CHANGELOG_BEFORE_ENTRY:
        problems += fail("joining no fragment changed the changelog")
    try:
        ci.join_fragments(CHANGELOG_BEFORE_ENTRY.replace("## [Unreleased]", "## [0.3.0]"), [FRAGMENT])
        problems += fail("a changelog without an Unreleased section was joined into")
    except ValueError:
        pass
    return problems


def case_the_join_deletes_the_fragments_it_joined_and_refuses_an_invalid_one():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        os.makedirs(os.path.join(root, "changelog.d"))

        def write(path, text):
            with open(os.path.join(root, path), "w", encoding="utf-8", newline="") as handle:
                handle.write(text)

        write("CHANGELOG.md", CHANGELOG_BEFORE_ENTRY)
        write("changelog.d/README.md", "How to write a fragment.\n")
        write("changelog.d/b.md", "### Fixed\n\n- Another fix.\n")
        write("changelog.d/a.md", FRAGMENT)
        write("changelog.d/c.md", "### Changed\n\n- A second change.\n")
        write("changelog.d/z.md", "A line with no section.\n")
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            refused = ci.changelog_join(root)
        with open(os.path.join(root, "CHANGELOG.md"), encoding="utf-8", newline="") as handle:
            untouched = handle.read() == CHANGELOG_BEFORE_ENTRY
        if refused == 0 or not untouched or len(os.listdir(os.path.join(root, "changelog.d"))) != 5:
            problems += fail("an invalid fragment did not stop the join before it changed anything")
        os.remove(os.path.join(root, "changelog.d", "z.md"))
        write("CHANGELOG.md", CHANGELOG_BEFORE_ENTRY.replace("## [Unreleased]", "## [0.3.0]"))
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            refused = ci.changelog_join(root)
        if refused == 0 or len(os.listdir(os.path.join(root, "changelog.d"))) != 4:
            problems += fail("a changelog without Unreleased did not stop the join with its fragments kept")
        write("CHANGELOG.md", CHANGELOG_BEFORE_ENTRY)
        with contextlib.redirect_stdout(io.StringIO()):
            code = ci.changelog_join(root)
        with open(os.path.join(root, "CHANGELOG.md"), encoding="utf-8", newline="") as handle:
            joined = handle.read()
        left = sorted(os.listdir(os.path.join(root, "changelog.d")))
    if code != 0 or joined != HAND_APPENDED:
        problems += fail(f"the join in file-name order did not write the hand-appended changelog:\n{joined}")
    if left != ["README.md"]:
        problems += fail(f"the join left fragments behind or took the README: {left}")
    return problems


def case_two_pull_requests_adding_fragments_merge_without_conflict():
    """Why fragments exist: two lines appended under Unreleased by two open pull requests conflict;
    two fragment files do not."""
    with tempfile.TemporaryDirectory() as root:
        def git(*args):
            return subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@e", *args], cwd=root,
                                  capture_output=True, text=True)

        def commit(branch, path, text):
            git("checkout", "-q", "-b", branch, "main")
            os.makedirs(os.path.join(root, "changelog.d"), exist_ok=True)
            with open(os.path.join(root, path), "w", encoding="utf-8") as handle:
                handle.write(text)
            git("add", "-A")
            git("commit", "-q", "-m", branch)

        git("init", "-q", "-b", "main")
        with open(os.path.join(root, "CHANGELOG.md"), "w", encoding="utf-8") as handle:
            handle.write(CHANGELOG_BEFORE_ENTRY)
        git("add", "-A")
        git("commit", "-q", "-m", "base")
        commit("one", "changelog.d/one.md", "### Fixed\n\n- One.\n")
        commit("two", "changelog.d/two.md", "### Fixed\n\n- Two.\n")
        lines = CHANGELOG_BEFORE_ENTRY.split("\n")
        for branch, line in (("old-a", "- Old A."), ("old-b", "- Old B.")):
            git("checkout", "-q", "-b", branch, "main")
            at = lines.index("- A changed default. Map: left alone.") + 1
            with open(os.path.join(root, "CHANGELOG.md"), "w", encoding="utf-8") as handle:
                handle.write("\n".join(lines[:at] + [line] + lines[at:]))
            git("commit", "-q", "-am", branch)
        fragments = git("merge-tree", "--write-tree", "one", "two").returncode
        appended = git("merge-tree", "--write-tree", "old-a", "old-b").returncode
    if appended == 0:
        return fail("two lines appended at the same place merged cleanly: the fixture no longer shows the conflict")
    return 0 if fragments == 0 else fail("two pull requests each adding a fragment conflict")


FIXTURES = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fixtures")


def _fixture(name):
    with open(os.path.join(FIXTURES, name), encoding="utf-8") as handle:
        return handle.read()


def _block(text):
    """A build's failure output around one "What went wrong" text."""
    return f"FAILURE: Build failed with an exception.\n\n* What went wrong:\n{text}\n\n* Try:\n> Run with --stacktrace.\n"


def case_a_dropped_or_rate_limited_download_is_a_download_failure():
    """The two failures that each cost a release check a long job: a TLS handshake the server ended,
    which no Gradle setting retries, and a rate limit that outlasted Gradle's own retries."""
    problems = 0
    for name in ("download-failure-handshake.txt", "download-failure-429.txt"):
        if not ci.download_failure(_fixture(name)):
            problems += fail(f"{name} was not read as a download failure")
    return problems


def case_a_failure_that_is_not_a_download_is_not_rerun():
    problems = 0
    for what, text in (
        ("a missing artifact", "Execution failed for task ':plugin:functionalTest'.\n> Could not resolve all files "
                               "for configuration ':plugin:testRuntimeClasspath'.\n   > Could not find "
                               "org.junit:junit-bom:5.11.4."),
        ("a 401", "Could not resolve all files for configuration ':compileClasspath'.\n> Could not GET "
                  "'https://repo.example.org/a.pom'. Received status code 401 from server: Unauthorized"),
        ("failing tests", "Execution failed for task ':plugin:test'.\n> There were failing tests. See the report."),
        ("a compile error", "Execution failed for task ':plugin:compileKotlin'.\n> Compilation error. See log."),
    ):
        if ci.download_failure(_block(text)):
            problems += fail(f"{what} was read as a download failure")
    if ci.download_failure("BUILD SUCCESSFUL in 3s\n"):
        problems += fail("a build with no failure block was read as a download failure")
    return problems


def _scripted(root, outcomes):
    """A command that prints and exits as `outcomes` says, one entry per run, counting its runs."""
    script = os.path.join(root, "build.py")
    with open(script, "w", encoding="utf-8") as handle:
        handle.write("import json, os, sys\n"
                     f"count = os.path.join({root!r}, 'runs')\n"
                     "runs = int(open(count).read()) if os.path.exists(count) else 0\n"
                     "open(count, 'w').write(str(runs + 1))\n"
                     f"text, code = json.load(open({os.path.join(root, 'outcomes.json')!r}))[runs]\n"
                     "sys.stdout.write(text)\nsys.exit(code)\n")
    with open(os.path.join(root, "outcomes.json"), "w", encoding="utf-8") as handle:
        json.dump(outcomes, handle)
    return [sys.executable, script]


def _retried(outcomes):
    """(exit code, runs, pauses, output) of the rerun subcommand over a scripted command."""
    import contextlib
    import io

    with tempfile.TemporaryDirectory() as root:
        pauses = []
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = ci.rerun_on_download_failure(_scripted(root, outcomes), pause=0, sleep=pauses.append)
        with open(os.path.join(root, "runs"), encoding="utf-8") as handle:
            runs = int(handle.read())
    return code, runs, pauses, out.getvalue()


def case_a_build_that_failed_on_a_download_runs_once_more():
    handshake = _fixture("download-failure-handshake.txt")
    problems = 0
    code, runs, pauses, out = _retried([[handshake, 1], ["BUILD SUCCESSFUL\n", 0]])
    if (code, runs, pauses) != (0, 2, [0]):
        problems += fail(f"a download failure then a pass should exit 0 after 2 runs and one pause, "
                         f"got exit {code}, {runs} runs, pauses {pauses}")
    if "Remote host terminated the handshake" not in out or "Could not GET" not in out:
        problems += fail("the first run's output, or the line naming why it reran, is missing")
    code, runs, pauses, _ = _retried([[_fixture("download-failure-429.txt"), 1], ["BUILD SUCCESSFUL\n", 0]])
    if (code, runs, pauses) != (0, 2, [300]):
        problems += fail(f"a 429 then a pass should exit 0 after 2 runs and one 300s pause, got exit "
                         f"{code}, {runs} runs, pauses {pauses}")
    code, runs, _, _ = _retried([[handshake, 1], [handshake, 1]])
    if code == 0 or runs != 2:
        problems += fail(f"two download failures should fail after 2 runs, got exit {code}, {runs} runs")
    code, runs, pauses, _ = _retried([[_block("Compilation error. See log."), 3]])
    if (code, runs, pauses) != (3, 1, []):
        problems += fail(f"a compile error should exit 3 after one run and no pause, got exit {code}, "
                         f"{runs} runs, pauses {pauses}")
    return problems


def _downloaded(outputs, mirrored=False, **options):
    """(exit code, commands run, pauses, output) of download_dependencies over scripted builds, in a
    Gradle home with Central's mirror installed or not. Each command ends with whether it still was."""
    commands, pauses, results = [], [], iter(outputs)

    out = io.StringIO()
    with tempfile.TemporaryDirectory() as home, contextlib.redirect_stdout(out):
        installed = os.path.join(home, "init.d", "yoriwake-central-mirror.gradle")
        if mirrored:
            with contextlib.redirect_stderr(io.StringIO()):
                ci.install_central_mirror(home, os.path.join(home, "m2"), reachable=lambda: True)

        def run(command):
            commands.append([*command, os.path.exists(installed) and os.path.getsize(installed) > 0])
            text, code = next(results)
            return code, text

        code = ci.download_dependencies(ci.DOWNLOAD_SETS["all"], run=run, sleep=pauses.append, gradle_home=home, **options)
        if mirrored and not os.path.exists(installed):
            raise AssertionError("the fixture builds are told the path of a script that is gone")
    return code, commands, pauses, out.getvalue()


def _refused(status, repository="https://repo.maven.apache.org/maven2/"):
    return _block("Execution failed for task ':core:downloadDependencies'.\n> Could not resolve all files for configuration "
                  "':core:compileClasspath'.\n   > Could not download asm-9.10.1.jar (org.ow2.asm:asm:9.10.1)\n      > Could not GET "
                  f"'{repository}org/ow2/asm/asm/9.10.1/asm-9.10.1.jar'. "
                  f"Received status code {status} from server: refused")


def case_the_release_s_download_waits_out_a_repository_that_refuses_for_now():
    problems = 0
    passed = ["BUILD SUCCESSFUL\n", 0]
    if not ci.refused_for_now(_fixture("download-failure-429.txt")):
        problems += fail("Gradle's own report of a 429, with a cause it does not repeat, is not read as a refusal")
    for status in (429, 503):
        code, commands, pauses, _ = _downloaded([[_refused(status), 1]] * 2 + [passed])
        if (code, len(commands), pauses) != (0, 3, [60, 120]):
            problems += fail(f"two {status}s then an answer: exit {code}, {len(commands)} tries, pauses {pauses}")
    code, commands, pauses, out = _downloaded([[_refused(429), 1]] * 4)
    if (code, len(commands), pauses) != (1, 4, [60, 120, 240]):
        problems += fail(f"a 429 every time: exit {code}, {len(commands)} tries, pauses {pauses}")
    if "gh run rerun" not in out.splitlines()[-1] or "--failed" not in out.splitlines()[-1]:
        problems += fail(f"a 429 that outlasts every wait does not end with what to do: {out.splitlines()[-1]}")
    return problems


# Gradle 8.14's own words for a jar whose bytes the file does not hold.
WRONG_CHECKSUM = _block(
    "Execution failed for task ':core:downloadDependencies'.\n> Dependency verification failed for configuration "
    "':core:compileClasspath'\n  One artifact failed verification: asm-9.10.1.jar (org.ow2.asm:asm:9.10.1) from repository MavenRepo")


def case_a_download_that_fails_with_the_mirror_asks_central_at_once():
    problems = 0
    passed, mirror = ["BUILD SUCCESSFUL\n", 0], ci.CENTRAL_MIRROR
    missing = _block(f"Could not resolve all files for configuration ':a'.\n> Could not find org.a:a:1.\n  Searched in:\n    - {mirror}")
    for what, text in (("a 429", _refused(429, mirror)), ("a 404", missing),
                       ("a dropped connection", _block(f"> Could not GET '{mirror}a.pom'.\n   > Connect timed out"))):
        code, commands, pauses, _ = _downloaded([[text, 1], passed], mirrored=True)
        if (code, [command[-1] for command in commands], pauses) != (0, [True, False], []):
            problems += fail(f"{what} of the mirror: exit {code}, asked the mirror {[c[-1] for c in commands]}, pauses {pauses}")
    code, commands, pauses, _ = _downloaded([[_refused(429, mirror), 1], [_refused(429), 1], passed], mirrored=True)
    if (code, [command[-1] for command in commands], pauses) != (0, [True, False, False], [60]):
        problems += fail(f"the mirror, then Central refuse: exit {code}, pauses {pauses}")
    # The Portal's refusal is not the mirror's: Central would refuse sooner, not later.
    code, commands, pauses, _ = _downloaded([[_refused(429, "https://plugins.gradle.org/m2/"), 1], passed], mirrored=True)
    if (code, [command[-1] for command in commands], pauses) != (0, [True, True], [60]):
        problems += fail(f"the Portal refuses beside a working mirror: exit {code}, pauses {pauses}")
    # The home a job names, not the one under the user's.
    saved = os.environ.get("GRADLE_USER_HOME")
    try:
        os.environ["GRADLE_USER_HOME"] = "/a/home"
        if ci.default_gradle_home() != "/a/home":
            problems += fail("the mirror goes from another Gradle home than the build's")
    finally:
        os.environ.pop("GRADLE_USER_HOME")
        if saved is not None:
            os.environ["GRADLE_USER_HOME"] = saved
    return problems


def case_a_wrong_checksum_is_asked_for_nowhere_else_and_names_the_command():
    problems = 0
    for what, text in (("alone", WRONG_CHECKSUM), ("beside a refusal", WRONG_CHECKSUM + _refused(429, ci.CENTRAL_MIRROR))):
        code, commands, pauses, out = _downloaded([[text, 1]], mirrored=True)
        if (code, len(commands), pauses) != (1, 1, []):
            problems += fail(f"a wrong checksum {what}: exit {code}, {len(commands)} tries, pauses {pauses}")
        if "::error" not in out or "python3 .github/pin_dependencies.py" not in out:
            problems += fail(f"a wrong checksum {what} does not name the command that repairs it: {out!r}")
        code, runs, pauses, out = _retried([[text, 1]])
        if (code, runs, pauses) != (1, 1, []) or "python3 .github/pin_dependencies.py" not in out:
            problems += fail(f"a build with a wrong checksum {what}: exit {code}, {runs} runs, {out!r}")
    return problems


def case_the_release_s_download_fails_at_once_on_any_other_error():
    problems = 0
    broken = _block("Execution failed for task ':core:compileKotlin'.\n> Compilation error. See log.")
    for what, text in (
        ("a 404", _refused(404)), ("a 401", _refused(401)),
        ("a missing artifact", _block("Could not resolve all files for configuration ':a'.\n> Could not find org.a:a:1.")),
        ("a dropped connection", _fixture("download-failure-handshake.txt")),
        ("a 429 beside another failure", _refused(429) + broken),
        ("another failure before a 429", broken + _refused(429)),
        ("a version that reads like a status", _block("Could not GET 'https://r.example/a-429.pom'.\n> Read timed out")),
        ("a 429 beside another cause of the same failure", _block(
            "Could not resolve all files for configuration ':a'.\n> Could not resolve org.a:a:1.\n"
            "   > Could not GET 'https://r.example/a.pom'. Received status code 429 from server: Too Many Requests\n"
            "> Could not resolve org.b:b:2.\n   > No matching variant of org.b:b:2 was found.")),
        ("no failure block", "Killed\n"),
    ):
        code, commands, pauses, _ = _downloaded([[text, 3]])
        if (code, len(commands), pauses) != (3, 1, []):
            problems += fail(f"{what}: exit {code}, {len(commands)} tries, pauses {pauses}")
    # A refusal that gives way to another error ends with that error.
    code, commands, _, out = _downloaded([[_refused(429), 1], [broken, 3]])
    if (code, len(commands)) != (3, 2) or "gh run rerun" in out:
        problems += fail(f"an error behind a 429 was hidden: exit {code}, {len(commands)} tries, {out!r}")
    return problems


def case_the_release_s_download_covers_the_modules_a_job_names():
    """One command for the whole build or for one plugin's, from the repositories the build declares;
    jobs that start together each wait a part of `spread` first."""
    problems = 0
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    with open(os.path.join(root, "settings.gradle.kts"), encoding="utf-8") as handle:
        modules = sorted(re.findall(r'^include\("([\w-]+)"\)', handle.read(), re.M))
    if sorted(ci.DOWNLOAD_SETS["all"]) != modules:
        problems += fail(f"the set `all` names {sorted(ci.DOWNLOAD_SETS['all'])}, the build {modules}")
    for name in ("maven", "plugin"):
        with open(os.path.join(root, name, "build.gradle.kts"), encoding="utf-8") as handle:
            needed = {name, *re.findall(r'project\(":([\w-]+)"\)', handle.read())}
        if not needed <= set(ci.DOWNLOAD_SETS[name]):
            problems += fail(f"the set `{name}` lacks {sorted(needed - set(ci.DOWNLOAD_SETS[name]))}")
    _, commands, pauses, _ = _downloaded([["", 0]], spread=60, delay=lambda low, high: (low + high) / 2)
    if pauses != [30] or [part for part in commands[0][:-1] if part.endswith(":downloadDependencies")] \
            != [f":{module}:downloadDependencies" for module in ci.DOWNLOAD_SETS["all"]]:
        problems += fail(f"a spread start paused {pauses} and ran {commands}")
    if "--no-daemon" not in commands[0]:
        problems += fail("the download leaves a Gradle daemon alive beside a publishing job's secrets")
    with open(ci.DOWNLOAD_INIT, encoding="utf-8") as handle:
        script = handle.read()
    if "'downloadDependencies'" not in script or re.search(r"\brepositories\s*[.{]|https?://", script):
        problems += fail("the download's init script has no such task, or names a repository of its own")
    # A lenient view, or one over fewer configurations, passes without the files and leaves the refusal
    # to a later step.
    if "lenient" in script or "configurations.findAll { it.canBeResolved }.each" not in script \
            or "}.files.files" not in script:
        problems += fail("the download's init script does not insist on every configuration's files")
    # CycloneDX passes without a POM it could not download, and its SBOM then names no licence.
    walk = ("findByName('cyclonedxDirectBom')\n            if (bom != null) {\n                downloadPoms(project, bom.includeConfigs",
            '@pom")).singleFile', "if (!parent.isEmpty()) {\n            wanted.add(")
    if any(part not in script for part in walk):
        problems += fail("the download's init script leaves the SBOM's POMs to a step that passes without them")
    return problems


# What lets a build take bytes that are not pinned, on a command line or in a settings file.
UNPINNED = re.compile(r"dependency[-.]verification[ =:]+(?:off|lenient)|write-verification-metadata|"
                      r"(?:^|\s)-F[ =]?(?:off|lenient)\b", re.I | re.M)
# Each release job outside the rehearsal's suites that runs Gradle, and the set it downloads first.
RELEASE_DOWNLOADS = {"verify": "all", "publish": "plugin", "publish-maven": "plugin"}


def release_download_problems(job, modules, before=""):
    """What lets a release job resolve a file that is not pinned, ask Central before its mirror, or
    build, or read a secret, before everything is downloaded; `before` is the workflow's text ahead of its jobs."""
    steps = _steps(job)
    found = []
    mirror = [i for i, step in enumerate(steps) if re.search(r"^        run: python3 \.github/ci\.py central-mirror$", step, re.M)]
    download = [i for i, step in enumerate(steps)
                if re.search(rf"^        run: python3 \.github/ci\.py download-dependencies {modules}$", step, re.M)]
    later = [i for i, step in enumerate(steps) if "./gradlew" in step or "secrets." in step]
    if len(download) != 1 or not later or download[0] > later[0]:
        found.append("builds, or reads a secret, before it downloaded the dependencies")
    elif re.search(r"^        (?:if|continue-on-error):", steps[download[0]], re.M):
        found.append("may skip the download, or carry on without it")
    if len(mirror) != 1 or not download or mirror[0] > download[0] or re.search(r"^        if:", steps[mirror[0]], re.M):
        found.append("downloads before it asks the mirror")
    if UNPINNED.search(before + job) or re.search(r"(?:\s-I|--init-script)(?![ =]*\.github/progress\.init\.gradle\b)", job):
        found.append("may take a file that is not pinned")
    if "cache-disabled: true" not in job or "cache-read-only" in job or re.search(r"uses: actions/cache\b|^ +cache: ", job, re.M):
        found.append("restores a cache another job wrote")
    return found


def case_the_release_asks_the_mirror_then_downloads_then_builds():
    jobs = _workflow_jobs("release.yml")
    with open(RELEASE, encoding="utf-8") as handle:
        before = handle.read().split("\njobs:\n")[0]
    problems = 0
    gradle = {name for name, job in jobs.items() if "./gradlew" in job and not name.startswith("suite-")}
    if gradle != set(RELEASE_DOWNLOADS):
        problems += fail(f"release.yml: the jobs that run Gradle are {sorted(gradle)}, this case reads {sorted(RELEASE_DOWNLOADS)}")
    mirror = ("      - name: Central's mirror first\n        continue-on-error: true\n"
              "        run: python3 .github/ci.py central-mirror\n")
    for name, modules in RELEASE_DOWNLOADS.items():
        job = jobs[name]
        problems += sum(fail(f"release.yml: `{name}` {problem}") for problem in release_download_problems(job, modules, before))
        step = re.search(rf"      - name: [^\n]+\n        run: python3 \.github/ci\.py download-dependencies {modules}\n", job)[0]
        build = re.search(r"\./gradlew [:\w]+", job)[0]
        only = "        if: github.event_name == 'workflow_dispatch'\n"
        for what, edited in (
            ("no download", job.replace(step, "")),
            ("a download on a dispatch alone", job.replace(step, step + only)),
            ("a download after the first build", job.replace(step, "") + step),
            ("a download whose failure is dropped", job.replace(step, step.rstrip("\n") + " || true\n")),
            ("a download of less", job.replace(step, step.replace(f" {modules}\n", " maven\n"))),
            ("no mirror", job.replace(mirror, "")),
            ("the mirror after the download", job.replace(mirror, "").replace(step, step + mirror)),
            ("the mirror on a dispatch alone", job.replace(mirror, mirror + only)),
            ("a build without verification", job.replace(build, f"{build} --dependency-verification=off", 1)),
            ("a lenient build", job.replace(build, f"{build} --dependency-verification lenient", 1)),
            ("a build with a script of its own", job.replace(build, f"{build} -I other.gradle", 1)),
            ("a lenient build, in short", job.replace(build, f"{build} -F lenient", 1)),
            ("a build that pins what it is served", job.replace(build, f"{build} --write-verification-metadata sha256", 1)),
            ("verification off in the environment",
             job.replace("    steps:\n", "    env:\n      GRADLE_OPTS: -Dorg.gradle.dependency.verification=off\n    steps:\n", 1)),
            ("a restored cache", job.replace("cache-disabled: true", "cache-read-only: true")),
            ("setup-java's cache", job.replace("          java-version: '21'\n", "          java-version: '21'\n          cache: gradle\n")),
            ("a cache of its own", job.replace(mirror, "      - uses: actions/cache/restore@x\n" + mirror)),
        ):
            if edited == job or not release_download_problems(edited, modules):
                problems += fail(f"`{name}`: {what} passed")
    return problems


def case_every_build_of_this_repository_checks_what_it_resolves():
    """The pinned file covers POMs and module files, only what an IDE asks for is trusted by name, nothing the
    workflows or the build files say turns it off, and the wrapper's own download is pinned."""
    problems = 0
    with open(pin_dependencies.METADATA, encoding="utf-8") as handle:
        text = handle.read()
    pinned = pin_dependencies.read(text)
    # The whole file as the script writes it: its settings, and nothing it does not write.
    if pin_dependencies.write(pinned) != text:
        problems += fail("gradle/verification-metadata.xml was edited by hand: run python3 .github/pin_dependencies.py")
    weak = [key for key, (values, origin) in pinned.items()
            if origin not in pin_dependencies.COMPARED or not all(re.fullmatch("[0-9a-f]{64}", v) for v in values)]
    if not pinned or weak:
        problems += fail(f"files pinned without a SHA-256 or its origin: {weak or 'none is pinned'}")
    settings = ElementTree.fromstring(pin_dependencies.HEADER + "</verification-metadata>")
    space = f"{{{pin_dependencies.NAMESPACE}}}"
    if settings.findtext(f"{space}configuration/{space}verify-metadata") != "true":
        problems += fail("POMs and module files are not checked")
    if [rule.get("file") for rule in settings.iter(f"{space}trust")] != [".*-sources[.]jar", ".*-javadoc[.]jar", "gradle-.*-src[.]zip"]:
        problems += fail("more than an IDE's files is trusted by name")
    texts = {os.path.join(WORKFLOWS, name) for name in os.listdir(WORKFLOWS)}
    texts |= {os.path.join(REPOSITORY, path) for path in ("gradle.properties", "settings.gradle.kts", "build.gradle.kts",
                                                          *(f"{module}/build.gradle.kts" for module in ci.DOWNLOAD_SETS["all"]))}
    for path in sorted(texts):
        with open(path, encoding="utf-8") as handle:
            build = handle.read()
        if UNPINNED.search(build) or re.search("disableDependencyVerification|dependencyVerificationMode", build):
            problems += fail(f"{os.path.relpath(path, REPOSITORY)} may take a file that is not pinned")
        # Central by its own shorthand and nothing else, the plugins' settings included: the pinned files are
        # compared there. The `publishing` block's repositories are written to, never resolved from.
        if path.endswith(".kts"):
            reads = re.sub(r"^publishing \{\n.*?^\}", "", build, flags=re.M | re.S)
            reads = re.sub(r"^repositories \{\n    mavenCentral\(\)\n\}", "", reads, flags=re.M)
            if re.search(r"\brepositories\s*[.{]|pluginManagement|dependencyResolutionManagement|googleapis", reads):
                problems += fail(f"{os.path.relpath(path, REPOSITORY)} resolves from more than Maven Central")
    with open(os.path.join(REPOSITORY, "gradle", "wrapper", "gradle-wrapper.properties"), encoding="utf-8") as handle:
        if not re.search(r"^distributionSha256Sum=[0-9a-f]{64}$", handle.read(), re.M):
            problems += fail("the wrapper downloads Gradle without a checksum")
    return problems


def case_a_version_without_a_checksum_is_named_with_the_command():
    """Read from the build files, so a forgotten update fails here within seconds and without a download."""
    problems = 0
    with open(pin_dependencies.METADATA, encoding="utf-8") as handle:
        modules = {key[:3] for key in pin_dependencies.read(handle.read())}
    declared = set()
    for path in ("build.gradle.kts", *(f"{module}/build.gradle.kts" for module in ci.DOWNLOAD_SETS["all"])):
        with open(os.path.join(REPOSITORY, path), encoding="utf-8") as handle:
            text = handle.read()
        values = dict(re.findall(r'^val (\w+) = "([^"]+)"$', text, re.M))
        text = re.sub(r"\$(\w+)", lambda name: values.get(name[1], name[0]), text)
        declared |= set(re.findall(r'\("([\w.-]+):([\w.-]+):([\w.-]+)(?::[\w-]+)?"\)', text))
        declared |= {(name, f"{name}.gradle.plugin", version) for name, version in
                     re.findall(r'^    id\("([\w.-]+)"\) version "([^"]+)"', text, re.M)}
        declared |= {(f"org.jetbrains.kotlin.{name}", f"org.jetbrains.kotlin.{name}.gradle.plugin", version) for name, version in
                     re.findall(r'^    kotlin\("([\w.-]+)"\) version "([^"]+)"', text, re.M)}
    if len(declared) < 20:
        problems += fail(f"this case reads only {len(declared)} declared versions")
    for module in sorted(declared - modules):
        problems += fail(f"{':'.join(module)} has no checksum: run python3 .github/pin_dependencies.py and commit "
                         "gradle/verification-metadata.xml")
    return problems


def case_a_file_is_pinned_only_when_the_repositories_agree():
    problems = 0
    a, b, c = "a" * 64, "b" * 64, "c" * 64
    both, portal = pin_dependencies.FROM_BOTH, pin_dependencies.FROM_PORTAL
    for what, args, expected in (
        ("Central and its mirror", ([a], a, a, None), ([a], both)),
        ("the same bytes on the Portal", ([a], a, a, a), ([a], both)),
        ("the Portal's own copy", ([b], a, a, b), None),
        ("the Portal's own copy, not the one Gradle was served", ([a], a, a, b), None),
        ("the Portal's own copy, accepted", ([b], a, a, b, True), ([a, b], pin_dependencies.FROM_BOTH_AND_PORTAL)),
        ("the Portal alone", ([a], None, None, a), ([a], portal)),
        ("a mirror with other bytes", ([a], a, b, None, True), None),
        ("a mirror with other bytes that Gradle was served", ([b], a, b, None, True), None),
        ("a mirror that lacks it", ([a], a, None, None), None),
        ("a mirror that alone has it", ([a], None, a, None), None),
        ("a mirror that has what only the Portal should", ([a], None, a, a), None),
        ("a file no repository has", ([a], None, None, None), None),
        ("bytes no repository holds", ([c], a, a, b, True), None),
        ("one of two served copies unknown", ([a, c], a, a, b, True), None),
    ):
        try:
            got = pin_dependencies.judged(*args)
        except ValueError:
            got = None
        if got != expected:
            problems += fail(f"{what}: {got}, not {expected}")
    return problems


def case_pinning_keeps_what_was_pinned_and_refuses_other_bytes():
    problems = 0
    a, b = "a" * 64, "b" * 64
    old, new, gone = [("g", "m", version, f"m-{version}.jar") for version in ("1", "2", "0")]
    both = pin_dependencies.FROM_BOTH
    before = {old: ([a, b], both), gone: ([a], both)}
    asked = []

    def ask(key):
        asked.append(key)
        return b, b, None

    pinned, refused = pin_dependencies.pin({old: ([b], ""), new: ([b], "")}, before, ask=ask)
    if refused or asked != [new] or pinned != {old: ([a, b], both), new: ([b], both)}:
        problems += fail(f"a new version beside a pinned one: {pinned}, refused {refused}, asked for {asked}")
    pinned, refused = pin_dependencies.pin({old: ([b], "")}, {old: ([a], "o")}, every=True, ask=ask)
    if pinned or len(refused) != 1 or "does not change" not in refused[0]:
        problems += fail(f"a pinned version served with other bytes: {pinned}, refused {refused}")
    asked.clear()
    pin_dependencies.pin({old: ([b], "")}, before, every=True, ask=ask)
    if asked != [old]:
        problems += fail(f"--all asked for {asked}")
    c = "c" * 64
    for what, portal, kept in (("the Portal's copy accepted before", b, True), ("another copy of the Portal's", c, False)):
        pinned, refused = pin_dependencies.pin({old: ([a], "")}, before, every=True, ask=lambda _: (a, a, portal))
        if (pinned == {old: ([a, b], pin_dependencies.FROM_BOTH_AND_PORTAL)}) != kept or bool(refused) == kept:
            problems += fail(f"--all and {what}: {pinned}, refused {refused}")
    asked.clear()
    pin_dependencies.pin({old: ([b], "")}, {old: ([b], "Generated by Gradle")}, ask=ask)
    if asked != [old]:
        problems += fail("a file Gradle pinned by itself was kept without a comparison")

    def unanswered(key):
        raise OSError("timed out")

    pinned, refused = pin_dependencies.pin({new: ([b], "")}, {}, ask=unanswered)
    if pinned or len(refused) != 1:
        problems += fail(f"a repository that did not answer: {pinned}, refused {refused}")
    text = pin_dependencies.write({old: ([a, b], 'x "&" y'), new: ([b], "o")})
    if pin_dependencies.read(text) != {old: ([a, b], 'x "&" y'), new: ([b], "o")}:
        problems += fail(f"what is written is not what is read: {text}")
    return problems


def case_a_repository_s_answer_is_its_own_bytes_or_none():
    import urllib.error

    class Answer(io.BytesIO):
        url = "https://plugins-artifacts.gradle.org/x"

    def answers(*given):
        left = list(given)

        def opener(url, timeout):
            answer = left.pop(0)
            if isinstance(answer, int):
                raise urllib.error.HTTPError(url, answer, "", {"Retry-After": "54"} if answer == 429 else {}, None)
            if isinstance(answer, Exception):
                raise answer
            return answer
        return opener

    problems, waits = 0, []
    digest = hashlib.sha256(b"x").hexdigest()
    redirected = Answer(b"x")
    redirected.url = "https://repo.maven.apache.org/maven2/x"
    for what, given, expected in (("its bytes", [Answer(b"x")], digest), ("no such file", [404], None),
                                  ("Central's file behind a redirect", [redirected], None),
                                  ("an answer after a refusal", [429, OSError("reset"), Answer(b"x")], digest)):
        got = pin_dependencies.served("https://r/", "g/x", pin_dependencies.CENTRAL_HOSTS, answers(*given), waits.append)
        if got != expected:
            problems += fail(f"{what}: {got}")
    if waits != [55, 15]:
        problems += fail(f"a refusal that names its 54 s, then a dropped connection, were waited out for {waits}")
    for what, given, tries in (("forbidden", [403], 1), ("refused every time", [429] * 8, 8)):
        waits.clear()
        try:
            got = pin_dependencies.served("https://r/", "g/x", (), answers(*given), waits.append)
        except urllib.error.HTTPError:
            if len(waits) != tries - 1:
                problems += fail(f"{what}: gave up after {len(waits) + 1} tries, not {tries}")
            continue
        problems += fail(f"{what} was read as an answer: {got}")
    asked, original = [], pin_dependencies.served
    pin_dependencies.served = lambda base, path, elsewhere=(): asked.append((base, path, tuple(elsewhere)))
    try:
        pin_dependencies.sources(("g.h", "m", "1", "m-1.jar"))
    finally:
        pin_dependencies.served = original
    path = "g/h/m/1/m-1.jar"
    if asked != [("https://repo.maven.apache.org/maven2/", path, ()), (ci.CENTRAL_MIRROR, path, ()),
                 ("https://plugins.gradle.org/m2/", path, ("repo.maven.apache.org", "repo1.maven.org"))]:
        problems += fail(f"a file is compared across {asked}")
    return problems


def case_a_refused_pin_leaves_the_file_as_it_was():
    problems = 0
    key, a, b = ("g", "m", "1", "m-1.jar"), "a" * 64, "b" * 64
    before = {("g", "m", "0", "m-0.jar"): ([a], "o")}
    saved = pin_dependencies.METADATA, pin_dependencies.sources, subprocess.call, os.getcwd()
    try:
        with tempfile.TemporaryDirectory() as root:
            pin_dependencies.METADATA = os.path.join(root, "verification-metadata.xml")
            both, portal = pin_dependencies.FROM_BOTH, pin_dependencies.FROM_BOTH_AND_PORTAL
            for what, had, built, served, flags, replaced in (
                ("the mirror disagrees", {}, 0, (b, a, None), [], None), ("the build fails", {}, 1, (a, a, None), [], None),
                ("the mirror disagrees", before, 0, (b, a, None), [], None), ("the build fails", before, 1, (a, a, None), [], None),
                ("all agree", before, 0, (a, a, None), [], ([a], both)),
                ("the Portal has another copy", before, 0, (a, a, b), [], None),
                ("the Portal's other copy is accepted", before, 0, (a, a, b), ["--portal-copies"], ([a, b], portal)),
                ("a pinned file is not asked for again", {key: ([a], both)}, 0, (b, b, None), [], ([a], both)),
                ("--all asks again", {key: ([a], both)}, 0, (b, b, None), ["--all"], None),
            ):
                old = pin_dependencies.write(had) if had else None
                if old:
                    with open(pin_dependencies.METADATA, "w", encoding="utf-8") as handle:
                        handle.write(old)

                def gradle(command, cwd, env):
                    # A home in use does not open again the POMs it read before, and Gradle leaves them out.
                    if set(os.listdir(env["GRADLE_USER_HOME"])) - {"gradle.properties"}:
                        raise AssertionError("Gradle resolves in a home that is not empty")
                    with open(pin_dependencies.METADATA, encoding="utf-8") as handle:
                        # Gradle adds to the file it finds: an old version's entry would stay for ever.
                        if pin_dependencies.read(handle.read()):
                            raise AssertionError("Gradle adds to the old entries")
                    with open(pin_dependencies.METADATA, "w", encoding="utf-8") as handle:
                        handle.write(pin_dependencies.write({key: ([a], "Generated by Gradle")}))
                    return built

                subprocess.call = gradle
                pin_dependencies.sources = lambda _: served
                with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                    code = pin_dependencies.main(flags)
                left = None
                if os.path.exists(pin_dependencies.METADATA):
                    with open(pin_dependencies.METADATA, encoding="utf-8") as handle:
                        left = handle.read()
                wanted = pin_dependencies.write({key: replaced}) if replaced else old
                if left != wanted or (code == 0) != bool(replaced):
                    problems += fail(f"{what}, {len(had)} pinned before: exit {code}, left {left!r}")
    finally:
        pin_dependencies.METADATA, pin_dependencies.sources, subprocess.call = saved[:3]
        os.chdir(saved[3])
    return problems


def case_output_the_console_cannot_encode_passes_through_untouched():
    """A Windows runner's console is cp1252: a character Gradle wrote in another encoding, decoded
    and re-encoded on the way through, raised there and lost the build's exit code."""
    import io

    raw = b"caf\xe9 \xff\x81 done\n"
    console = io.TextIOWrapper(io.BytesIO(), encoding="cp1252", errors="strict")
    original = sys.stdout
    sys.stdout = console
    error = None
    try:
        code, _ = ci.run_teed([sys.executable, "-c", f"import sys; sys.stdout.buffer.write({raw!r})"])
        console.flush()
        passed = console.buffer.getvalue()
    except UnicodeError as raised:
        error = raised
    finally:
        sys.stdout = original
    if error is not None:
        return fail(f"teeing bytes the console cannot encode raised {error!r}")
    if code != 0 or passed != raw:
        return fail(f"the output did not pass through as written: exit {code}, {passed!r}")
    return 0


def case_on_windows_the_wrapper_script_runs_as_its_batch_file():
    """CreateProcess cannot start the shell script."""
    command = ci.runnable(["./gradlew", "build", "--console=plain"], windows=True)
    if command != [os.path.abspath("gradlew.bat"), "build", "--console=plain"]:
        return fail(f"./gradlew on Windows ran as {command}")
    if ci.runnable(["./gradlew", "build"], windows=False) != ["./gradlew", "build"]:
        return fail("./gradlew elsewhere was rewritten")
    return 0


def case_the_unit_job_names_the_command_for_a_missing_checksum():
    if "ci.py rerun-on-download-failure -- ./gradlew build :agent:jacocoTestReport" not in _workflow_jobs("verify.yml")["build"]:
        return fail("verify.yml: the unit job's build does not run through ci.py, which names the command")
    return 0


def bare_gradle_calls(job):
    """The lines of a job's text that call `./gradlew` other than through the download rerun."""
    return [line.strip() for line in job.splitlines()
            if "./gradlew" in line and not line.lstrip().startswith("#")
            and "ci.py rerun-on-download-failure -- ./gradlew" not in line]


def case_the_matrix_builds_through_the_download_rerun():
    with open(os.path.join(WORKFLOWS, "matrix.yml"), encoding="utf-8") as handle:
        jobs = release_jobs(handle.read())
    problems = 0
    for name in ("unit", "cell", "capture", "select"):
        if "./gradlew" not in jobs.get(name, ""):
            problems += fail(f"matrix.yml: the {name} job runs no Gradle build this case can read")
        for line in bare_gradle_calls(jobs.get(name, "")):
            problems += fail(f"matrix.yml: {name} builds outside the download rerun: {line}")
    if not bare_gradle_calls("        run: ./gradlew -p samples/demo test\n"):
        problems += fail("a bare ./gradlew step passed")
    return problems


def _workflow_jobs(name):
    with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as handle:
        return release_jobs(handle.read())


def _steps(job):
    """A job's steps, each without its comment lines."""
    return ["\n".join(line for line in step.splitlines() if not line.lstrip().startswith("#"))
            for step in re.split(r"\n(?=      - )", job)[1:]]


# Each corpus job: it builds a guest, so it restores the project's dependency pack first.
CORPUS_JOBS = {"sweep-project.yml": ("record", "shard", "replay"), "recording-cost.yml": ("arms", "rows")}
# A grant of `actions: read` lets a job read another run's artifacts: only the jobs that look up an
# earlier run's pack, and the caller that must grant it to the record job.
ACTIONS_READ = {"sweep.yml": ("plan", "project"), "sweep-project.yml": ("record",),
                "recording-cost.yml": ("arms", "rows")}


def dependency_pack_problems(workflows):
    """What a sweep's or recording-cost run's jobs miss of the dependency pack, over {file: jobs}."""
    problems = []
    for name, wanted in CORPUS_JOBS.items():
        for job_name in wanted:
            steps = _steps(workflows[name].get(job_name, ""))
            builds = [i for i, step in enumerate(steps) if re.search(r"bench/(run|commit_replay)\.py", step)]
            restores = [i for i, step in enumerate(steps) if "bench/deps_pack.py restore" in step]
            if not builds or not restores or restores[0] > builds[0]:
                problems.append(f"{name} {job_name}: no pack restored before its first build")
            for step in steps:
                restoring = "bench/deps_pack.py restore" in step or (
                    "actions/download-artifact@" in step and "deps" in step)
                if restoring and "continue-on-error: true" not in step:
                    problems.append(f"{name} {job_name}: a pack restore can fail the job")
            if not any("bench/deps_pack.py report" in step and "if: ${{ !cancelled() }}" in step
                       for step in steps):
                problems.append(f"{name} {job_name}: no line says what it downloaded, failed or not")
            if job_name in ("shard", "replay") and not any(
                    "actions/download-artifact@" in step and "name: ${{ needs.record.outputs.deps }}" in step
                    for step in steps):
                problems.append(f"{name} {job_name}: does not restore its own record job's pack")
            uploads = [i for i, step in enumerate(steps)
                       if "actions/upload-artifact@" in step and "steps.deps.outputs.name" in step]
            if job_name != "record":
                if uploads:
                    problems.append(f"{name} {job_name}: uploads a pack; only the record job does")
                continue
            isolated = [i for i, step in enumerate(steps) if "name: record the isolated map" in step]
            stop = [i for i, step in enumerate(steps) if "--stop" in step and "deps_pack.py pack" in step]
            if not uploads or not isolated or uploads[0] > isolated[0]:
                problems.append(f"{name} record: no pack uploaded before the isolated recording")
            if not stop or not uploads or stop[0] > uploads[0]:
                problems.append(f"{name} record: the pack is not taken after the Gradle daemons stop")
            for i in uploads + stop:
                if "continue-on-error: true" not in steps[i] or "timeout-minutes:" not in steps[i]:
                    problems.append(f"{name} record: a pack step can fail the job or outlast its bound")
    for name, jobs in workflows.items():
        for job_name, job in jobs.items():
            reads_actions = "actions: read" in job
            if reads_actions != (job_name in ACTIONS_READ.get(name, ())):
                problems.append(f"{name} {job_name}: {'grants' if reads_actions else 'lacks'} actions: read")
            for grant in re.findall(r"^\s+([a-z-]+): write$", job, re.M):
                # The two merges write their draft releases; no job that runs guest code writes.
                if (name, job_name, grant) not in (("sweep.yml", "merge", "contents"),
                                                   ("sweep.yml", "narrow-merge", "contents")):
                    problems.append(f"{name} {job_name}: grants {grant}: write")
    return problems


def case_every_corpus_job_starts_from_the_dependency_pack():
    workflows = {name: _workflow_jobs(name) for name in ("sweep.yml", "sweep-project.yml", "recording-cost.yml")}
    problems = sum(fail(problem) for problem in dependency_pack_problems(workflows))
    for what, edit in (
            ("a shard without its restore", lambda w: w["sweep-project.yml"].update(
                shard=w["sweep-project.yml"]["shard"].replace("bench/deps_pack.py restore", "true"))),
            ("a replay restoring another pack", lambda w: w["sweep-project.yml"].update(
                replay=w["sweep-project.yml"]["replay"].replace("needs.record.outputs.deps }}", "steps.x.outputs.y }}"))),
            ("a record job silent when its build failed", lambda w: w["sweep-project.yml"].update(
                record=w["sweep-project.yml"]["record"].replace("if: ${{ !cancelled() }}\n        continue-on-error: true\n        run: python3 bench/deps_pack.py report", "continue-on-error: true\n        run: python3 bench/deps_pack.py report"))),
            ("a replay granted actions: read", lambda w: w["sweep-project.yml"].update(
                replay=w["sweep-project.yml"]["replay"].replace("permissions:\n", "permissions:\n      actions: read\n", 1))),
            ("a pack taken with the daemons running", lambda w: w["sweep-project.yml"].update(
                record=w["sweep-project.yml"]["record"].replace("--stop", "--status")))):
        edited = {name: dict(jobs) for name, jobs in workflows.items()}
        edit(edited)
        if not dependency_pack_problems(edited):
            problems += fail(f"{what} passed")
    return problems


# The jobs that build the plugin under test unless handed it: each restores the run's one publish.
PUBLISHED_PLUGIN_USERS = ("sweep-project.yml", "history.yml")
# The job that publishes it, and the job of the same file that must wait for it.
PUBLISHED_PLUGIN_WAITERS = {"sweep.yml": "project", "history.yml": "shard"}


def published_plugin_problems(workflows):
    """Each job of a sweep or history run that would publish the plugin under test itself: one that
    runs `bench/run.py`, or `commit_replay.py`/`history_replay.py --publish`, without restoring the
    `plugin-under-test` artifact before it and pointing `YORIWAKE_PUBLISHED` at its stamp. Hundreds
    of such publishes in one run drew Maven Central's rate limit and lost projects' rows."""
    problems = []
    for name in PUBLISHED_PLUGIN_USERS:
        for job_name, job in workflows[name].items():
            steps = _steps(job)
            builds = [i for i, step in enumerate(steps) if "bench/run.py" in step or (
                re.search(r"bench/(commit|history)_replay\.py", step) and "--publish" in step)]
            if not builds:
                continue
            restores = [i for i, step in enumerate(steps)
                        if "actions/download-artifact@" in step and "name: plugin-under-test" in step]
            if not restores or restores[0] > builds[0]:
                problems.append(f"{name} {job_name}: does not restore plugin-under-test before its first build")
            if not re.search(r"^    env:\n(?:      .*\n)*?      YORIWAKE_PUBLISHED: \S", job, re.M):
                problems.append(f"{name} {job_name}: does not set YORIWAKE_PUBLISHED for the job")
    for name, waiter in PUBLISHED_PLUGIN_WAITERS.items():
        jobs = workflows[name]
        if not any("bench/publish_once.py" in job and "name: plugin-under-test" in job
                   for job in jobs.values()):
            problems.append(f"{name}: no job publishes plugin-under-test")
        if not re.search(r"^    needs: \[[^\]]*\bpublish\b", jobs.get(waiter, ""), re.M):
            problems.append(f"{name} {waiter}: does not wait for the publish job")
    return problems


def case_every_job_that_measures_restores_the_one_published_plugin():
    names = set(PUBLISHED_PLUGIN_USERS) | set(PUBLISHED_PLUGIN_WAITERS)
    workflows = {name: _workflow_jobs(name) for name in names}
    problems = sum(fail(problem) for problem in published_plugin_problems(workflows))
    for what, edit in (
            ("a slice without the restore", lambda w: w["sweep-project.yml"].update(
                shard=w["sweep-project.yml"]["shard"].replace("name: plugin-under-test", "name: other"))),
            ("a replay without the stamp", lambda w: w["sweep-project.yml"].update(
                replay=w["sweep-project.yml"]["replay"].replace("YORIWAKE_PUBLISHED:", "OTHER:"))),
            ("a history shard without the restore", lambda w: w["history.yml"].update(
                shard=w["history.yml"]["shard"].replace("name: plugin-under-test", "name: other"))),
            ("a shard that starts before the publish", lambda w: w["history.yml"].update(
                shard=w["history.yml"]["shard"].replace("needs: [plan, publish, preflight]", "needs: [plan, preflight]"))),
            ("a sweep without its publish job", lambda w: w["sweep.yml"].pop("publish"))):
        edited = {name: dict(jobs) for name, jobs in workflows.items()}
        edit(edited)
        if not published_plugin_problems(edited):
            problems += fail(f"{what} passed")
    return problems


def history_preflight_problems(jobs):
    """What would let a failed history preflight cost the run its shards: a shard whose list does
    not fall back to the plan's, or whose condition needs the preflight to have passed."""
    problems = []
    shard = jobs.get("shard", "")
    if "fromJSON(needs.preflight.outputs.shards || needs.plan.outputs.shards)" not in shard:
        problems.append("history.yml shard: its list does not fall back to the plan's")
    condition = re.search(r"^    if: (.*(?:\n      .*)*)", shard, re.M)
    if not condition or "!cancelled()" not in condition.group(1) \
            or "needs.preflight.result" in condition.group(1):
        problems.append("history.yml shard: its condition needs the preflight to have passed")
    if "--preflight" not in jobs.get("merge", ""):
        problems.append("history.yml merge: does not read the preflight's verdicts")
    return problems


def _history_step(root, opener, stubs, **env):
    """One of history.yml's steps run in `root` with `stubs`, `{command: Python body}`, first on the path."""
    with open(os.path.join(WORKFLOWS, "history.yml"), encoding="utf-8") as handle:
        script = _sweep_step(handle.read(), opener)
    bin_dir = os.path.join(root, "bin")
    os.makedirs(bin_dir)
    for name, body in stubs.items():
        _stub(bin_dir, name, body)
    return subprocess.run(["bash", "-c", script], cwd=root, capture_output=True, text=True, env={
        **os.environ, "PATH": bin_dir + os.pathsep + os.environ.get("PATH", ""),
        "GITHUB_OUTPUT": os.path.join(root, "output"), "GITHUB_STEP_SUMMARY": os.path.join(root, "summary"),
        "GITHUB_SHA": "sha", **env})


def case_a_history_run_compares_with_the_run_it_names_and_stands_without_it():
    problems = 0
    for against, window, refused in (("", "latest", False), ("5", "set", False), ("12a", "set", True),
                                     ("5", "latest", True)):
        with tempfile.TemporaryDirectory() as root:
            done = _history_step(root, "\n      - id: plan", {"python3": "print('[]')\n"}, AGAINST=against,
                                 WINDOW=window, PROJECTS="all", ISOLATED="", CARRY_MAP="false")
        if (done.returncode != 0) is not refused:
            problems += fail(f"against={against!r} with window {window}: exit {done.returncode}, "
                             f"{done.stdout}{done.stderr}")
    drafts = [{"tag_name": tag, "created_at": at, "assets": [{"name": name, "id": number}]}
              for tag, at, name, number in (
                  ("history-5", "day 1", "history.json", 1), ("history-5", "day 3", "history.json", 3),
                  ("history-5", "day 4", "history.md", 4), ("history-55", "day 9", "history.json", 9),
                  ("history-5", "day 2", "history.json", 2))]
    gh = f"""import json, subprocess, sys
if sys.argv[1] == "release":
    raise SystemExit(0)
url = sys.argv[-1] if "/assets/" in sys.argv[-1] else ""
if url:
    print({{"3": json.dumps({{"projects": {{}}}}), "2": "not found"}}[url.rsplit("/", 1)[1]])
else:
    query = sys.argv[sys.argv.index("--jq") + 1]
    raise SystemExit(subprocess.run(["jq", "-r", query], input=json.dumps(DRAFTS), text=True).returncode)
"""
    python = """import json, sys
if sys.argv[2] == "merge":
    json.dump({"missing": [], "not_measured": []}, open("history.json", "w"))
else:
    print("PAGE", *sys.argv[3:])
"""
    for listed, against, compared, warned in (
            (drafts, "5", "--against 5=against.json", False), (drafts, "", "", False),
            (drafts, "7", "", True), (drafts[-1:], "5", "", True)):
        with tempfile.TemporaryDirectory() as root:
            done = _history_step(root, "\n      - name: merge, and attach to a draft release",
                                 {"gh": f"DRAFTS = {listed!r}\n" + gh, "python3": python}, AGAINST=against,
                                 WINDOW="set", PLAN="[]", RUN="8", REPO="o/r")
            page = open(os.path.join(root, "history.md")).read().strip() if done.returncode == 0 else ""
        if done.returncode or page != f"PAGE history.json {compared}".strip() \
                or ("::warning::" in done.stdout) is not warned:
            problems += fail(f"against={against!r}: exit {done.returncode}, {page!r}, {done.stdout}{done.stderr}")
    return problems


def case_a_failed_history_preflight_takes_no_shard_out():
    jobs = _workflow_jobs("history.yml")
    problems = sum(fail(problem) for problem in history_preflight_problems(jobs))
    for what, edit in (
            ("a shard list without the fallback", lambda j: j.update(shard=j["shard"].replace(
                " || needs.plan.outputs.shards", ""))),
            ("a shard that needs the preflight to pass", lambda j: j.update(shard=j["shard"].replace(
                "${{ !cancelled() &&", "${{ !cancelled() && needs.preflight.result == 'success' &&"))),
            ("a shard with the default condition", lambda j: j.update(shard=re.sub(
                r"^    if: .*(?:\n      .*)*\n", "", j["shard"], flags=re.M))),
            ("a merge that ignores the verdicts", lambda j: j.update(merge=j["merge"].replace(
                "--preflight", "--other")))):
        edited = dict(jobs)
        edit(edited)
        if not history_preflight_problems(edited):
            problems += fail(f"{what} passed")
    return problems


# A step that sets a job up for builds, and one that builds: Gradle, Maven, or a script that runs them.
SETUP_STEP = re.compile(r"- uses: (?:gradle/actions/setup-gradle|(?:actions|oracle-actions)/setup-java)@")
BUILD_STEP = re.compile(r"\./gradlew|gradlew\.bat|\bmvn\b|bench/|scripts/|ci\.py (?:gradle-seed|rerun-on-download-failure)")


def central_mirror_problems(workflows):
    """Each job, over {file: {job: text}}, that sets up a JDK yet builds before asking Central's
    mirror, or whose mirror step could fail it."""
    problems = []
    for name, jobs in workflows.items():
        for job_name, job in jobs.items():
            steps = _steps(job)
            setups = [i for i, step in enumerate(steps) if SETUP_STEP.search(step)]
            if not setups:
                continue
            mirrors = [i for i, step in enumerate(steps) if ".github/ci.py central-mirror" in step]
            builds = [i for i, step in enumerate(steps) if BUILD_STEP.search(step) and i not in mirrors]
            if not mirrors or mirrors[0] < setups[-1] or (builds and builds[0] < mirrors[0]):
                problems.append(f"{name} {job_name}: builds before asking Central's mirror, or never")
            elif "continue-on-error: true" not in steps[mirrors[0]]:
                problems.append(f"{name} {job_name}: the mirror step can fail the job")
    return problems


def case_every_job_with_a_jdk_asks_central_s_mirror():
    names = sorted(os.listdir(WORKFLOWS))
    workflows = {name: _workflow_jobs(name) for name in names if name.endswith(".yml")}
    problems = sum(fail(problem) for problem in central_mirror_problems(workflows))
    unmirrored = "      - uses: actions/setup-java@x\n      - run: ./gradlew build\n"
    late = unmirrored + "      - continue-on-error: true\n        run: python3 .github/ci.py central-mirror\n"
    required = ("      - uses: actions/setup-java@x\n      - run: python3 .github/ci.py central-mirror\n"
                "      - run: ./gradlew build\n")
    for what, job in (("a job without the step", unmirrored), ("a step after the build", late),
                      ("a step that can fail the job", required)):
        if not central_mirror_problems({"x.yml": {"j": "  j:\n    steps:\n" + job}}):
            problems += fail(f"{what} passed")
    return problems


def case_the_mirror_step_installs_for_gradle_and_maven_or_nothing():
    """Reachable, the init script goes into the Gradle home and a settings file into ~/.m2, and the
    harnesses learn both; unreachable, nothing changes; setup-java's settings file takes the profile,
    one with profiles of its own is kept."""
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        gradle, maven = os.path.join(root, "gradle"), os.path.join(root, "m2")
        if ci.install_central_mirror(gradle, maven, reachable=lambda: False) or os.path.exists(gradle) \
                or os.path.exists(maven):
            problems += fail("an unreachable mirror still installed something")
        lines = ci.install_central_mirror(gradle, maven, reachable=lambda: True)
        installed = os.path.join(gradle, "init.d", "yoriwake-central-mirror.gradle")
        if lines != [f"YORIWAKE_CENTRAL_MIRROR={ci.CENTRAL_MIRROR}", f"YORIWAKE_CENTRAL_MIRROR_INIT={installed}",
                     f"MVNW_REPOURL={ci.CENTRAL_MIRROR.rstrip('/')}"]:
            problems += fail(f"the step exported {lines}")
        with open(installed, encoding="utf-8") as handle, open(ci.CENTRAL_MIRROR_INIT, encoding="utf-8") as source:
            if handle.read() != source.read():
                problems += fail("the installed init script is not the repository's")
        with open(os.path.join(maven, "settings.xml"), encoding="utf-8") as handle:
            settings = handle.read()
        if f"<url>{ci.CENTRAL_MIRROR}</url>" not in settings or "<activeProfile>yoriwake-central-mirror<" not in settings:
            problems += fail(f"the Maven settings do not list the mirror in an active profile: {settings}")
        # Maven merges every repository's versions for a range: Central's id is taken over, not kept behind.
        if "<mirrorOf>central</mirrorOf>" not in settings:
            problems += fail(f"the Maven settings leave the central id to Central: {settings}")
        ci.install_central_mirror(gradle, maven, reachable=lambda: True)
        with open(os.path.join(maven, "settings.xml"), encoding="utf-8") as handle:
            if handle.read() != settings:
                problems += fail("a second run changed the settings again")
        # What setup-java writes before the step runs: its servers, which the profile joins.
        java = "<settings>\n  <servers><server><id>github</id></server></servers>\n</settings>\n"
        with open(os.path.join(maven, "settings.xml"), "w", encoding="utf-8") as handle:
            handle.write(java)
        ci.install_central_mirror(gradle, maven, reachable=lambda: True)
        with open(os.path.join(maven, "settings.xml"), encoding="utf-8") as handle:
            merged = handle.read()
        try:
            mirrors = [(m.findtext("mirrorOf"), m.findtext("url"))
                       for m in ElementTree.fromstring(merged).iter("mirror")]
        except ElementTree.ParseError:
            mirrors = None
        if "<id>github</id>" not in merged or "<activeProfile>yoriwake-central-mirror<" not in merged \
                or mirrors != [("central", ci.CENTRAL_MIRROR)]:
            problems += fail(f"the profile did not join setup-java's settings: {merged}")
        for own in ("<settings><profiles><profile><id>mine</id></profile></profiles></settings>",
                    "<settings><mirrors><mirror><id>mine</id></mirror></mirrors></settings>"):
            with open(os.path.join(maven, "settings.xml"), "w", encoding="utf-8") as handle:
                handle.write(own)
            ci.install_central_mirror(gradle, maven, reachable=lambda: True)
            with open(os.path.join(maven, "settings.xml"), encoding="utf-8") as handle:
                if handle.read() != own:
                    problems += fail(f"a settings file with its own mirrors or profiles was changed: {own}")
        ran = []
        with open(os.path.join(root, "listing.txt"), "w", encoding="utf-8") as handle:
            handle.write("")
        saved = os.environ.get(ci.CENTRAL_MIRROR_INIT_ENV)
        os.environ[ci.CENTRAL_MIRROR_INIT_ENV] = installed
        try:
            ci.gradle_seed(os.path.join(root, "seed"), [os.path.join(root, "listing.txt")], "9.8.0",
                           run=lambda command, cwd, env: ran.append(command) or 0)
        finally:
            if saved is None:
                os.environ.pop(ci.CENTRAL_MIRROR_INIT_ENV)
            else:
                os.environ[ci.CENTRAL_MIRROR_INIT_ENV] = saved
        command = ran[0] if ran else []
        if "-I" not in command or command[command.index("-I") + 1] != installed:
            problems += fail(f"the Gradle seed does not resolve through the mirror: {ran}")
    return problems


def case_the_init_script_and_the_harnesses_agree_with_the_mirror_step():
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    expected = {
        ci.CENTRAL_MIRROR_INIT: f"'{ci.CENTRAL_MIRROR}'",
        os.path.join(root, "plugin", "src", "functionalTest", "kotlin", "io", "github", "zeuspizza", "yoriwake",
                     "gradle", "FunctionalCoverage.kt"): f'System.getenv("{ci.CENTRAL_MIRROR_INIT_ENV}")',
        os.path.join(root, "maven", "src", "functionalTest", "kotlin", "io", "github", "zeuspizza", "yoriwake",
                     "maven", "FunctionalMaven.kt"): f'System.getenv("{ci.CENTRAL_MIRROR_ENV}")',
    }
    problems = 0
    for path, text in expected.items():
        with open(path, encoding="utf-8") as handle:
            if text not in handle.read():
                problems += fail(f"{os.path.relpath(path, root)} does not read {text}")
    # The Plugin Portal sends a request for a Central artifact on to Central: the mirror goes before
    # it too, listed or the implicit one a build without plugin repositories resolves from.
    with open(ci.CENTRAL_MIRROR_INIT, encoding="utf-8") as handle:
        script = handle.read()
    for text in ("uri.host == 'plugins.gradle.org' && path(uri) == '/m2'",
                 "CentralMirror.mirrorFirst(settings.pluginManagement.repositories)",
                 "settings.pluginManagement.repositories.gradlePluginPortal()"):
        if text not in script:
            problems += fail(f"the init script leaves the Plugin Portal's way to Central open: {text} is gone")
    # Gradle lists a dynamic version's candidates from every repository: a Central entry gets the
    # mirror's URL in its place, while the Portal, which serves plugins of its own, keeps the mirror
    # before it.
    mirror_first = script.split("static void mirrorFirst", 1)[1].split("repositories.toList()", 1)[0]
    central = mirror_first.split("if (isCentral(repository.url))", 1)[-1].split("}", 1)[0]
    portal = mirror_first.split("isPortal(repository.url)", 1)[-1]
    if "repository.url = URL" not in central or "return" not in central:
        problems += fail("the init script keeps Central behind the mirror instead of replacing its URL")
    if "repositories.add(repositories.indexOf(repository), mirror)" not in portal:
        problems += fail("the init script no longer puts the mirror before the Plugin Portal")
    if "repo.maven.apache.org', 'repo1.maven.org'" not in script.split("static boolean isCentral", 1)[-1].split("}", 1)[0]:
        problems += fail("the init script no longer knows both of Central's hosts")
    # A build with dependency verification resolves unmirrored, in settings and in every project,
    # and so do its included builds and buildSrc, which the root build's file checks.
    skip = script.split("gradle.beforeSettings", 1)[1].split("CentralMirror.mirrorFirst", 1)[0]
    each = script.split("def eachProject", 1)[1].split("CentralMirror.mirrorFirst", 1)[0]
    if "gradle/verification-metadata.xml" not in skip or "return" not in skip or "if (verified)" not in each:
        problems += fail("the init script mirrors a build that has gradle/verification-metadata.xml")
    if "build = build.parent" not in skip:
        problems += fail("the init script mirrors an included build of a build with dependency verification")
    if "dependencyVerificationMode.toString() != 'OFF'" not in skip:
        problems += fail("the init script leaves a build run with --dependency-verification=off unmirrored")
    # This repository's own build has the file too, and its checksums were compared with the mirror's.
    if "'.github/central-mirror.init.gradle').exists()" not in skip or "checks && !own && new File" not in skip:
        problems += fail("the init script leaves this repository's own build unmirrored")
    return problems


def case_a_failed_shard_uploads_its_compile_gate_probe_log():
    """The probe that refuses a guest at the compile gate writes classes-task.log; a shard that fails
    there leaves it in the job's artifacts."""
    jobs = _workflow_jobs("sweep-project.yml")
    step = next((s for s in _steps(jobs.get("shard", "")) if "name: failed-shard-" in s), "")
    if "if: failure()" not in step or "classes-task.log" not in step:
        return fail("sweep-project.yml's shard job does not upload classes-task.log when it fails")
    problems = 0
    # A named shape set's scratch is a sibling folder `<project>.<set>`, which `<project>/**` misses.
    if "project }}.*/**/classes-task.log" not in step:
        problems += fail("the failed shard's upload misses a named shape set's scratch folder")
    # The record job's own probe log comes with its state: gone before the slice's first run.py.
    script = _sweep_step(jobs.get("shard", ""), "\n      - name: measure this slice")
    extract = script.find('tar -xzf "$RUNNER_TEMP/record/$NAME/state.tar.gz"')
    removal = script.find("-name classes-task.log -delete")
    first_run = script.find("python3 bench/run.py")
    if not -1 < extract < removal < first_run:
        problems += fail("a failed shard can upload the record job's classes-task.log as its own")
    return problems


def case_the_publish_jobs_restore_the_cache_of_the_job_that_publishes_on_main():
    """The plugin's publish needs what verify's capture job resolves on main, the JaCoCo agent with it."""
    problems = 0
    if ":plugin:publishToMavenLocal" not in _workflow_jobs("verify.yml").get("capture", ""):
        problems += fail("verify.yml capture no longer publishes the plugin")
    for name in ("history.yml", "sweep.yml"):
        if "GRADLE_BUILD_ACTION_CACHE_KEY_JOB: capture" not in _workflow_jobs(name).get("publish", ""):
            problems += fail(f"{name} publish does not restore verify's capture entry")
    return problems


FUNCTIONAL_SHARD_JOBS = ("functional-shard", "functional-gradle9-shard")


def _job_block(text, job):
    """A job's lines in a workflow, from its `  <job>:` line to the next job's."""
    found = re.search(rf"^  {re.escape(job)}:\n((?:(?:    .*)?\n)*)", text, re.M)
    return found.group(1) if found else None


def functional_evidence_problems(text):
    """Each functional shard job that would leave nothing behind when a flake fails it."""
    problems = []
    for job in FUNCTIONAL_SHARD_JOBS:
        block = _job_block(text, job)
        if block is None:
            problems.append(f"{job}: the job is gone")
            continue
        uploads = [step for step in block.split("\n      - ") if "upload-artifact@" in step]
        evidence = [step for step in uploads if ".gradle-test-kit-" in step]
        listing = [step for step in block.split("\n      - ") if "ci.py list-test-kit-homes" in step]
        if not listing or "if: always()" not in listing[0]:
            problems.append(f"{job}: no step lists what the TestKit homes' caches hold when it fails, "
                            f"and on every run for the seed")
        if not evidence:
            problems.append(f"{job}: a flake leaves nothing to diagnose: no upload of the TestKit homes")
        elif not all("if: failure()" in step and "include-hidden-files: true" in step for step in evidence):
            problems.append(f"{job}: the TestKit homes' upload is not on failure, or skips the hidden "
                            f"`.gradle-test-kit-*` directories")
        elif not any("plugin/build/test-kit-homes.txt" in step for step in evidence):
            problems.append(f"{job}: the upload leaves out the listing of what the homes downloaded")
        elif not any("plugin/build/test-kit-diagnostics/" in step for step in evidence):
            problems.append(f"{job}: the upload leaves out what the suite captured from a failed script compilation")
    return problems


def case_every_functional_shard_keeps_its_evidence_when_it_fails():
    with open(os.path.join(WORKFLOWS, "verify.yml"), encoding="utf-8") as handle:
        text = handle.read()
    return sum(fail(f"verify.yml: {problem}") for problem in functional_evidence_problems(text))


def case_a_shard_that_drops_its_evidence_is_reported():
    with open(os.path.join(WORKFLOWS, "verify.yml"), encoding="utf-8") as handle:
        text = handle.read()
    problems = 0
    block = _job_block(text, "functional-gradle9-shard") or ""
    for edited, expected in (
        (text.replace(block, block.replace("include-hidden-files: true", "include-hidden-files: false")),
         "skips the hidden"),
        (text.replace(block, block.replace(".gradle-test-kit-", ".gradle-elsewhere-")),
         "leaves nothing to diagnose"),
        (text.replace(block, block.replace("        if: always()\n        shell: bash\n        run: python3 .github/ci.py list",
                                           "        if: failure()\n        shell: bash\n        run: python3 .github/ci.py list", 1)),
         "when it fails"),
        (text.replace(block, block.replace("            plugin/build/test-kit-homes.txt\n", "", 1)),
         "leaves out the listing"),
        (text.replace(block, block.replace("            plugin/build/test-kit-diagnostics/\n", "", 1)),
         "failed script compilation"),
    ):
        found = [p for p in functional_evidence_problems(edited) if p.startswith("functional-gradle9-shard")]
        if edited == text:
            problems += fail(f"the fixture edit for {expected!r} no longer applies to verify.yml")
        elif not any(expected in problem for problem in found):
            problems += fail(f"an edited verify.yml was not reported for {expected!r}: {found}")
    return problems


FUNCTIONAL_TASKS = ("functionalTest", "functionalTestGradle9")


def windows_functional_problems(verify, matrix):
    """Why a pull request would wait for the functional suites on Windows, or a release would ship
    without them: they run in matrix.yml's Windows cells and in no verify.yml job."""
    problems = []
    for job in re.findall(r"^  ([\w-]+):\s*$", verify.split("\njobs:\n", 1)[-1], re.M):
        block = _job_block(verify, job) or ""
        if "runs-on: windows" not in block:
            continue
        # A command continued over lines is one command; `gradlew.bat` is the same launcher.
        for line in re.findall(r"gradlew(?:\.bat)?( [^\n]*)", re.sub(r"\\\n\s*", " ", block)):
            words, tasks, excluded = line.split(), set(), set()
            for before, word in zip([None] + words, words):
                if before == "-x":
                    excluded.add(word.rsplit(":", 1)[-1])
                elif not word.startswith("-") and before != "-p":
                    tasks.add(word.rsplit(":", 1)[-1])
            ran = tasks & set(FUNCTIONAL_TASKS)
            if tasks & {"build", "check"}:
                ran |= set(FUNCTIONAL_TASKS) - excluded
            if ran:
                problems.append(f"verify.yml: {job} runs {', '.join(sorted(ran))} on Windows, "
                                "which only the release check runs")
    cells = [cell["task"] for cell in json.loads(matrix)["cells"] if cell["os"] == "windows"]
    for task in FUNCTIONAL_TASKS:
        if task not in cells:
            problems.append(f"matrix-cells.json: no Windows cell runs {task}, and no pull request does either")
    return problems


def case_the_windows_functional_suites_run_in_the_release_check_only():
    with open(os.path.join(WORKFLOWS, "verify.yml"), encoding="utf-8") as handle:
        verify = handle.read()
    matrix = matrix_check.read(matrix_check.CELLS)
    problems = sum(fail(problem) for problem in windows_functional_problems(verify, matrix))
    unit = "./gradlew build -x functionalTest -x functionalTestGradle9 "
    for what, edited_verify, edited_matrix, expected in (
        ("a Windows build that keeps a functional suite", verify.replace(unit, "./gradlew build -x functionalTest "),
         matrix, "build-windows runs functionalTestGradle9"),
        ("a Windows job running a functional suite", verify.replace(unit, "./gradlew :plugin:functionalTest "),
         matrix, "build-windows runs functionalTest "),
        ("a matrix without a Windows Gradle 9 cell", verify,
         json.dumps({"cells": [cell for cell in json.loads(matrix)["cells"]
                               if (cell["os"], cell["task"]) != ("windows", "functionalTestGradle9")]}),
         "no Windows cell runs functionalTestGradle9"),
    ):
        if (edited_verify, edited_matrix) == (verify, matrix):
            problems += fail(f"the fixture edit for {what} no longer applies")
        elif not any(expected in problem for problem in windows_functional_problems(edited_verify, edited_matrix)):
            problems += fail(f"{what} passed")
    return problems


def case_the_test_kit_listing_names_each_cached_file_and_its_size():
    """What separates a jar that never arrived from one that arrived and could not be read."""
    import contextlib
    import io
    with tempfile.TemporaryDirectory() as root:
        home = os.path.join(root, "functionalTestGradle9", "work", ".gradle-test-kit-9.8.0")
        files = os.path.join(home, "caches", "modules-2", "files-2.1", "org.junit", "junit-bom", "5.11.4", "ab12")
        os.makedirs(files)
        with open(os.path.join(files, "junit-bom-5.11.4.pom"), "w", encoding="utf-8") as handle:
            handle.write("x" * 7)
        open(os.path.join(files, "empty.jar"), "w").close()
        if hasattr(os, "symlink") and sys.platform != "win32":
            os.symlink(os.path.join(files, "gone"), os.path.join(files, "dangling.jar"))
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = ci.main(["list-test-kit-homes", root])
    listing = out.getvalue()
    problems = 0
    if code != 0:
        problems += fail(f"listing a home exited {code}")
    for needle in (".gradle-test-kit-9.8.0", "junit-bom-5.11.4.pom\t7\t", "empty.jar\t0\t", "dangling.jar\tERROR"):
        if needle not in listing:
            problems += fail(f"the listing does not show {needle!r}: {listing!r}")
    return problems


def case_no_test_kit_home_is_said_rather_than_silent():
    import contextlib
    import io
    with tempfile.TemporaryDirectory() as root:
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = ci.main(["list-test-kit-homes", root])
    if code != 0 or "no TestKit home" not in out.getvalue():
        return fail(f"an empty build directory was not reported as having no home: {code}, {out.getvalue()!r}")
    return 0


def case_a_tooling_api_home_is_listed_too():
    import contextlib
    import io
    with tempfile.TemporaryDirectory() as root:
        files = os.path.join(root, "functionalTest", "work", ".gradle-tooling-api-8.14", "caches", "modules-2",
                             "files-2.1", "org.a", "b", "1", "ab12")
        os.makedirs(files)
        open(os.path.join(files, "b-1.jar"), "w").close()
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(io.StringIO()):
            ci.main(["list-test-kit-homes", root])
    if "b-1.jar\t0\t" not in out.getvalue():
        return fail(f"the Tooling API home's downloads were not listed: {out.getvalue()!r}")
    return 0


def case_the_gradle_seed_resolves_each_listed_module_but_not_the_fixtures_own():
    """A module resolves as its plain coordinate, so Gradle picks the variant a fixture does; an
    artifact file the plain module may not bring gets its own notation; metadata never does."""
    listing = "\n".join([
        "/w/plugin/build/tmp/functionalTest/work/.gradle-test-kit-8.14",
        "  caches/modules-2/files-2.1/org.junit/junit-bom/5.11.4/ab12/junit-bom-5.11.4.pom\t7\t2026-11-21T00:00:00Z",
        "  caches/modules-2/files-2.1/org.junit/junit-bom/5.11.4/cd34/junit-bom-5.11.4.module\t7\t2026-11-21T00:00:00Z",
        "  caches/modules-2/files-2.1/org.a/b/1.0/ef56/b-1.0.jar\t7\t2026-11-21T00:00:00Z",
        "  caches/modules-2/files-2.1/org.a/b/1.0/ef57/b-1.0-linux-x86_64.jar\t7\t2026-11-21T00:00:00Z",
        "  caches/modules-2/files-2.1/org.a/b/1.0/ef58/b-1.0.zip\t7\t2026-11-21T00:00:00Z",
        "  caches/modules-2/files-2.1/org.a/c/2/ff00/gone.jar\tERROR [Errno 2]",
        "  caches/modules-2/files-2.1/io.github.zeuspizza/yoriwake/0.1.0/aa00/yoriwake-0.1.0.jar\t7\t2026-11-21T00:00:00Z",
        "  caches/modules-2/files-2.1/dev.lib/core/2/aa01/core-2.jar\t7\t2026-11-21T00:00:00Z",
        "  caches/modules-2/files-2.1/dev/x/1/aa02/x-1.jar\t7\t2026-11-21T00:00:00Z",
        "  caches/modules-2/files-2.1/develocity/x/1/aa03/x-1.jar\t7\t2026-11-21T00:00:00Z"])
    expected = {"org.junit:junit-bom:5.11.4": {},
                "org.a:b:1.0": {"b-1.0.jar": "org.a:b:1.0@jar",
                                "b-1.0-linux-x86_64.jar": "org.a:b:1.0:linux-x86_64@jar",
                                "b-1.0.zip": "org.a:b:1.0@zip"},
                "develocity:x:1": {"x-1.jar": "develocity:x:1@jar"}}
    with tempfile.TemporaryDirectory() as root:
        path = os.path.join(root, "test-kit-homes.txt")
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(listing + "\n")
        found = ci.seed_coordinates([path, path])
        ran = []
        code = ci.gradle_seed(os.path.join(root, "seed"), [path], "9.8.0",
                              run=lambda command, cwd, env: ran.append((command, cwd, env,
                                  open(os.path.join(cwd, "coordinates.tsv"), encoding="utf-8").read(),
                                  open(os.path.join(cwd, "gradle", "wrapper", "gradle-wrapper.properties"),
                                       encoding="utf-8").read())) or 0)
    problems = 0
    if found != expected:
        problems += fail(f"the listing gave {found}, not {expected}")
    if code != 0 or len(ran) != 1:
        return problems + fail(f"the seed build ran {len(ran)} times and exited {code}")
    command, _, env, coordinates, wrapper = ran[0]
    if env.get("GRADLE_USER_HOME") != os.path.join(root, "seed") or "GRADLE_RO_DEP_CACHE" in env:
        problems += fail("the seed build does not write into the seed, or reads a read-only cache")
    if "gradle-9.8.0-bin.zip" not in wrapper or "distributionBase=PROJECT" not in wrapper:
        problems += fail(f"the seed build's Gradle is not 9.8.0 kept beside the build: {wrapper!r}")
    if "org.a:b:1.0\tb-1.0-linux-x86_64.jar\torg.a:b:1.0:linux-x86_64@jar\t" not in coordinates:
        problems += fail(f"the seed build's coordinates miss a classifier's notation: {coordinates!r}")
    return problems


def case_the_gradle_seed_resolves_again_what_it_already_holds():
    """Without it, a repository added to the seed build is asked by every fixture for every module
    seeded before."""
    with tempfile.TemporaryDirectory() as root:
        for path in ("org.a/b/1/ab12/b-1.jar", "org.a/b/1/cd34/b-1.pom", "dev/x/1/aa02/x-1.jar"):
            held = os.path.join(root, "seed", "caches", "modules-2", "files-2.1", *path.split("/"))
            os.makedirs(os.path.dirname(held))
            open(held, "w").close()
        listing = os.path.join(root, "test-kit-homes.txt")
        with open(listing, "w", encoding="utf-8") as handle:
            handle.write("  caches/modules-2/files-2.1/org.c/d/2/ef56/d-2.jar\t7\t2026-11-21T00:00:00Z\n")
        ran = []
        ci.gradle_seed(os.path.join(root, "seed"), [listing], "9.8.0", run=lambda command, cwd, env: ran.append(
            open(os.path.join(cwd, "coordinates.tsv"), encoding="utf-8").read()) or 0)
    if ran != ["org.a:b:1\tb-1.jar\torg.a:b:1@jar\norg.c:d:2\td-2.jar\torg.c:d:2@jar\n"]:
        return fail(f"the seed build does not resolve what the seed holds beside what is listed: {ran}")
    return 0


def case_the_gradle_seed_asks_the_fixtures_repositories_in_their_order():
    """A module of a repository the seed build lacks is only printed as not seeded, and every run
    downloads it again; one a repository is asked after is not recorded as missing there, and every
    fixture asks that repository for it."""
    # `google()` and the like, and a remote repository by its URL.
    shorthand = re.compile(r"""\b(google|mavenCentral|gradlePluginPortal)\(\)""")
    remote = re.compile(r"""\bmaven\b[\s({]*(?:url\s*=\s*)?(?:uri\()?\\?["'](https?://[^"'\\]+)""")
    block = re.search(r"^repositories \{\n(.*?)^\}", ci.SEED_BUILD, re.M | re.S)
    body = re.sub(r"(?m)^\s*//.*", "", block.group(1)) if block else ""
    asked = shorthand.findall(body)
    known = set(asked + remote.findall(body))
    declared = {}
    for dirpath, _, names in os.walk(os.path.join(REPOSITORY, "plugin", "src", "functionalTest")):
        for name in sorted(names):
            if name.endswith(".kt"):
                with open(os.path.join(dirpath, name), encoding="utf-8") as handle:
                    text = handle.read()
                for repository in shorthand.findall(text) + remote.findall(text):
                    declared.setdefault(repository, name)
    if not any(name.startswith("https://") for name in declared) or "google" not in declared:
        return fail("no fixture declares Google's repository or one by its URL: the search no longer applies")
    problems = 0
    for repository in sorted(set(declared) - known):
        problems += fail(f"{declared[repository]} declares {repository}, which the seed build does not ask")
    if asked != ["google", "mavenCentral", "gradlePluginPortal"]:
        problems += fail(f"the seed build asks {asked}, not in the order the Android fixtures do")
    return problems


def case_the_seed_size_counts_metadata_and_files():
    """An index that grew while no file was downloaded still counts as growth."""
    with tempfile.TemporaryDirectory() as root:
        if ci.gradle_seed_size(root) != (0, 0):
            return fail("a home without a cache was not empty")
        for path, text in (("caches/modules-2/files-2.1/org.a/b/1/ab/b-1.jar", "jar"),
                           ("caches/modules-2/metadata-2.107/descriptors/org.a/b/1/x/descriptor.bin", "index"),
                           ("caches/8.14/other.bin", "not the seed")):
            os.makedirs(os.path.dirname(os.path.join(root, path)), exist_ok=True)
            with open(os.path.join(root, path), "w", encoding="utf-8") as handle:
                handle.write(text)
        if ci.gradle_seed_size(root) != (2, 8):
            return fail(f"the seed size is {ci.gradle_seed_size(root)}, not (2, 8)")
    return 0


GRADLE_SEED_PATH = "path: ~/.gradle-seed/caches/modules-2"


def gradle_seed_problems(text, versions=None):
    """Each job that runs the Gradle functional suite, on its own or under the guards, without first
    restoring the fixture builds' seed and handing it to the suite; and a seed job that would save
    from a pull request, before its size check, or under other Gradle versions than the suites'.

    Central once did not serve a BOM to a fixture build and printed two guards NOT PROVED."""
    problems = []
    lines = text.splitlines()
    start = next((i for i, line in enumerate(lines) if line.startswith("jobs:")), len(lines))
    heads = [(i, m.group(1)) for i, line in enumerate(lines)
             if i > start and (m := re.match(r"^  ([\w-]+):\s*$", line))]
    for n, (head, name) in enumerate(heads):
        job = lines[head:heads[n + 1][0] if n + 1 < len(heads) else len(lines)]
        if name == "gradle-seed":
            block = "\n".join(job)
            condition = re.search(r"^    if: (.*)$", block, re.M)
            if not condition or "github.event_name == 'push'" not in condition.group(1):
                problems.append("job gradle-seed saves a seed from more than a push to main")
            check = block.find("the seed stays under ")
            limit = re.search(r"the seed stays under (\d+) MB.*?-le (\d+) \].*?over (\d+) MB", block, re.S)
            if limit and not int(limit.group(1)) * 1024 * 1024 == int(limit.group(2)) == int(limit.group(3)) * 1024 * 1024:
                problems.append(f"job gradle-seed names another size limit than it checks: {limit.groups()}")
            save = block.find("actions/cache/save@")
            if save < 0 or check < 0 or save < check:
                problems.append("job gradle-seed saves the seed before its size check, or never")
            elif GRADLE_SEED_PATH not in block[save:]:
                problems.append("job gradle-seed saves another path than the shards restore")
            if versions is not None:
                found = re.search(r"for version in ([^;\n]+); do", block)
                if not found or sorted(found.group(1).split()) != sorted(versions):
                    problems.append(f"job gradle-seed resolves under {found and found.group(1)!r}, "
                                    f"not the suites' Gradle versions {versions}")
            continue
        # `-x :plugin:functionalTest` is the unit build leaving the suite out.
        runs = [k for k, line in enumerate(job) if re.search(r"(?<!-x ):plugin:functionalTest(?!Classes)", line)
                or ("scripts/prove_guards.py" in line
                    and not any(flag in line for flag in ("--list-selection", "--against")))]
        if not runs:
            continue
        before = job[:runs[0] + 1]
        restored = any("actions/cache/restore@" in line
                       and any(GRADLE_SEED_PATH in later for later in before[k + 1:k + 4])
                       and not any(later.strip().startswith("if:") for later in before[k + 1:k + 4])
                       for k, line in enumerate(before))
        if not restored:
            problems.append(f"job {name} runs the Gradle functional suite without first restoring the seed "
                            f"under ~/.gradle-seed")
        elif not any("YORIWAKE_GRADLE_RO_DEP_CACHE=" in line for line in before):
            problems.append(f"job {name} restores the Gradle seed but does not set YORIWAKE_GRADLE_RO_DEP_CACHE")
    return problems


def _functional_gradle_versions():
    """The fixture Gradle versions the two functional suites run by default."""
    with open(os.path.join(REPOSITORY, "plugin", "build.gradle.kts"), encoding="utf-8") as handle:
        script = handle.read()
    plain = re.search(r'"functionalTest" to "([^"]+)"', script)
    nine = re.search(r'"functionalTestGradle9" to \(.*\?: "([^"]+)"\)', script)
    return [found.group(1) for found in (plain, nine) if found]


def case_every_job_running_the_gradle_suite_reads_the_seed():
    """matrix.yml, jdk-ea.yml and the release keep fresh downloads, as they did before the seed."""
    problems = 0
    versions = _functional_gradle_versions()
    if len(versions) != 2:
        problems += fail(f"plugin/build.gradle.kts names the suites' Gradle versions as {versions}")
    for name in ("verify.yml", "guards.yml"):
        with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as handle:
            text = handle.read()
        if name == "verify.yml" and "  gradle-seed:\n" not in text:
            problems += fail("verify.yml: no gradle-seed job builds the seed")
        for problem in gradle_seed_problems(text, versions):
            problems += fail(f"{name}: {problem}")
    return problems


def case_a_gradle_suite_job_without_the_seed_is_reported():
    problems = 0
    restore = ("      - uses: actions/cache/restore@0123456789012345678901234567890123456789 # v6.1.0\n"
               "        with:\n          " + GRADLE_SEED_PATH + "\n          key: gradle-seed-v1-1\n")
    handed = "      - run: echo \"YORIWAKE_GRADLE_RO_DEP_CACHE=$HOME/.gradle-seed/caches\" >> \"$GITHUB_ENV\"\n"
    suite = "      - run: ./gradlew :plugin:functionalTestGradle9\n"
    guards = "      - run: python3 scripts/prove_guards.py --mode full\n"
    job = "jobs:\n  build:\n    steps:\n"
    for body in (restore + handed + suite, restore + handed + guards,
                 restore + "      - run: YORIWAKE_GRADLE_RO_DEP_CACHE=x ./gradlew :plugin:functionalTest\n"):
        if gradle_seed_problems(job + body):
            problems += fail(f"a seeded job was reported: {gradle_seed_problems(job + body)}")
    for body, what in ((suite, "a job without the seed"), (guards, "a guard job without the seed"),
                       (suite + restore + handed, "a seed restored after the suite"),
                       (restore + suite, "a seed never handed to the suite"),
                       (restore.replace("        with:", "        if: github.event_name == 'push'\n        with:")
                        + handed + suite, "a seed restored only on some runs")):
        if not gradle_seed_problems(job + body):
            problems += fail(f"{what} passed")
    with open(os.path.join(WORKFLOWS, "verify.yml"), encoding="utf-8") as handle:
        text = handle.read()
    block = _job_block(text, "gradle-seed") or ""
    check = block[block.find("      # The repository's 10 GB"):block.find("      - uses: actions/cache/save@")]
    for edited, expected in (
        (text.replace(block, block.replace("github.event_name == 'push' && ", "")), "more than a push"),
        (text.replace(block, block.replace(check, "") + check), "before its size check"),
        (text.replace(block, block.replace("-le 943718400", "-le 524288000")), "another size limit"),
        (text.replace(block, block.replace("for version in 8.14 9.8.0", "for version in 8.14")),
         "not the suites' Gradle versions"),
    ):
        found = gradle_seed_problems(edited, _functional_gradle_versions())
        if edited == text:
            problems += fail(f"the fixture edit for {expected!r} no longer applies to verify.yml")
        elif not any(expected in problem for problem in found):
            problems += fail(f"an edited verify.yml was not reported for {expected!r}: {found}")
    return problems


REPOSITORY = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
README = "README.md"
BADGE = re.compile(r'src="https://img\.shields\.io/badge/line%20coverage%20%28gated%29-([^"]+)-brightgreen"')
GATED_MODULES = ("plugin", "agent")


def gate_minimums(root):
    """Each module's LINE minimum, as the whole percent its build file's gate enforces."""
    minimums = {}
    for module in GATED_MODULES:
        with open(os.path.join(root, module, "build.gradle.kts"), encoding="utf-8") as handle:
            found = re.findall(r'minimum = "0\.(\d\d)"\.toBigDecimal\(\)', handle.read())
        if len(found) != 1:
            raise ValueError(f"{module}/build.gradle.kts: expected one gate minimum, found {found}")
        minimums[module] = int(found[0])
    return minimums


def coverage_badge(message):
    """The README's coverage badge for a message: a static shields.io badge, cached by GitHub's image proxy."""
    from urllib.parse import quote

    return f'src="https://img.shields.io/badge/line%20coverage%20%28gated%29-{quote(message, safe="")}-brightgreen"'


def badge_problems(root):
    """The README's coverage badge claims the gates' minimums: what every commit on main meets."""
    from urllib.parse import unquote

    minimums = gate_minimums(root)
    with open(os.path.join(root, README), encoding="utf-8") as handle:
        found = BADGE.findall(handle.read())
    if len(found) != 1:
        return fail(f"{README}: expected one line coverage badge, found {len(found)}")
    message = unquote(found[0])
    expected = " · ".join(f"{module} ≥ {minimums[module]}%" for module in GATED_MODULES)
    if message != expected:
        return fail(f"{README}'s coverage badge says {message!r}, the build files' gates say {expected!r}")
    return 0


def case_the_coverage_badge_states_the_gates_minimums():
    """A ratchet that moves updates the badge in the same change, or this fails."""
    return badge_problems(REPOSITORY)


def case_a_badge_one_point_off_either_gate_is_reported():
    import io
    from contextlib import redirect_stdout

    problems = 0
    minimums = gate_minimums(REPOSITORY)
    for module in GATED_MODULES:
        off = dict(minimums, **{module: minimums[module] - 1})
        with tempfile.TemporaryDirectory() as root:
            for gated in GATED_MODULES:
                os.makedirs(os.path.join(root, gated))
                with open(os.path.join(root, gated, "build.gradle.kts"), "w", encoding="utf-8") as handle:
                    handle.write(f'minimum = "0.{minimums[gated]}".toBigDecimal()\n')
            message = " · ".join(f"{gated} ≥ {off[gated]}%" for gated in GATED_MODULES)
            with open(os.path.join(root, README), "w", encoding="utf-8") as handle:
                handle.write(f"<img {coverage_badge(message)}>\n")
            printed = io.StringIO()
            with redirect_stdout(printed):
                reported = badge_problems(root)
        said = printed.getvalue()
        if reported != 1 or f"{module} ≥ {off[module]}%" not in said or f"{module} ≥ {minimums[module]}%" not in said:
            problems += fail(f"a badge off by one on {module} was not reported with both values: {said!r}")
    return problems



RELEASE = os.path.join(WORKFLOWS, "release.yml")
JOB = re.compile(r"^  ([a-z][a-z-]*):$", re.MULTILINE)


def release_jobs(text):
    """Each job of a workflow's text, by name: the lines from its key to the next job's."""
    body = text.split("\njobs:\n", 1)[1]
    starts = list(JOB.finditer(body))
    return {m.group(1): body[m.start():(starts[i + 1].start() if i + 1 < len(starts) else len(body))]
            for i, m in enumerate(starts)}


def gradle_tasks(job):
    """The tasks each `./gradlew` call in a job's text asks for, one list per call; `-x` exclusions,
    `-I` init scripts and options left out. A call ends where its `run:` value does."""
    calls = []
    for match in re.finditer(r"\./gradlew\b", job):
        rest = job[match.end():]
        end = re.search(r"\n\s*(?:- |#|[a-z-]+:\s|$)", rest, re.MULTILINE)
        tokens = (rest[:end.start()] if end else rest).split()
        tasks, skip = [], False
        for token in tokens:
            if token in ("&&", "||", ";", "|", ">", ">>"):
                break
            if skip:
                skip = False
            elif token in ("-x", "-I", "--tests"):
                skip = True
            elif not token.startswith("-"):
                tasks.append(token)
        calls.append(tasks)
    return calls


# The files a rehearsal lists, built again by a tag at the rehearsal's version to compare with its
# attestations; and the release version's build of them when the comparison matched, with the checks
# that read the shipped files.
REHEARSAL_FILES = [":plugin:publishAllPublicationsToBuildLocalRepository",
                   ":maven:publishMavenPluginPublicationToBuildLocalRepository", ":plugin:bundleAgent", ":plugin:mergeSbom"]
RELEASE_ONLY = REHEARSAL_FILES + [":plugin:checkSbom", ":agent:verifyNoRuntimeDependencies",
                                  ":mcp:verifyNoRuntimeDependencies", ":maven:checkShadedStrings"]
# The tests that read a document run on a tag whose reused rehearsal does not vouch for one changed
# since: no document reaches a shipped file.
DOC_TESTS_IF = ("github.event_name == 'push' && steps.decision.outputs.decision == 'rehearsed' && "
                "steps.decision.outputs.checked_docs != 'false'")
FULL_BUILD_IF = "github.event_name == 'push' && steps.decision.outputs.decision != 'rehearsed'"


def _named_step(job, name):
    """The text of the step with this name in a job's text, up to the next step; empty if none."""
    match = re.search(rf"^      - name: {re.escape(name)}\n(?:(?!      - ).*\n)*", job, re.MULTILINE)
    if not match:
        return ""
    lines = match.group(0).split("\n")
    while lines and (not lines[-1].strip() or lines[-1].lstrip(" ").startswith("#")):
        lines.pop()
    return "\n".join(lines) + "\n"


def _uploaded(job, artifact):
    """The text of the upload-artifact step that saves this artifact; empty if none."""
    for step in re.split(r"\n(?=      - )", job):
        if "actions/upload-artifact@" in step and f"name: {artifact}\n" in step + "\n":
            return step
    return ""


# The rehearsal's suite jobs: the files each compares, the dependencies it downloads, the tasks that
# build those files, and the suite's own call. The shards' counts and tasks are held to verify.yml's by
# a case of their own.
UNSHARDED = "-Pyoriwake.functional.coverage=false"
SHARDED = '-Pyoriwake.functional.shard="$SHARD" -Pyoriwake.functional.shardTable=linux'
SUITE_CALL_END = '-PreleaseVersion="$VERSION" {}--console=plain -I .github/progress.init.gradle'
GRADLE_SUITE_FILES = [":plugin:functionalTestClasses", ":plugin:pluginUnderTestMetadata",
                      ":plugin:publishAllPublicationsToBuildLocalRepository", ":plugin:bundleAgent", ":plugin:mergeSbom"]
SUITE_JOBS = {
    "suite-unit": ("unit", "all", REHEARSAL_FILES, None,
                   "./gradlew build :plugin:publishAllPublicationsToBuildLocalRepository -x :plugin:functionalTest"
                   f" -x :plugin:functionalTestGradle9 {UNSHARDED} " + SUITE_CALL_END.format("")),
    "suite-gradle": ("gradle", "plugin", GRADLE_SUITE_FILES, "plugin/linux/functionalTest",
                     f"./gradlew :plugin:functionalTest -x functionalTestGradle9 {SHARDED} {UNSHARDED} "
                     + SUITE_CALL_END.format("--continue ")),
    "suite-gradle-nine": ("gradle", "plugin", GRADLE_SUITE_FILES, "plugin/linux/functionalTestGradle9",
                          f"./gradlew :plugin:functionalTestGradle9 {SHARDED} {UNSHARDED} "
                          + SUITE_CALL_END.format("--continue ")),
    "suite-maven": ("maven", "maven", [":maven:functionalTestClasses",
                                       ":maven:publishMavenPluginPublicationToFunctionalRepository"],
                    "maven/linux/functionalTest",
                    f"./gradlew :maven:functionalTest {SHARDED} " + SUITE_CALL_END.format("--continue ")),
}
# Each action a suite job uses, in order, with its inputs: nothing that restores a cache, reads an
# artifact, checks another commit out or leaves a token behind. The upload's inputs differ per job.
SUITE_ACTIONS = {"actions/checkout": "persist-credentials: false",
                 "actions/setup-java": "distribution: temurin java-version: '21'",
                 "gradle/actions/setup-gradle": "cache-disabled: true add-job-summary: on-failure",
                 "actions/upload-artifact": None}
ON_A_DISPATCH = "github.event_name == 'workflow_dispatch'"
ON_A_TAG = "github.event_name == 'push'"
ATTEST_PERMISSIONS = "contents: read id-token: write attestations: write"
SUMS_FROM_VERIFY = "${{ needs.verify.outputs.sums }}"
# What both attest jobs do, and all they do: nothing between the check of the list and the attestation
# may write another one.
ATTEST_STEPS = [
    {"uses": "actions/download-artifact", "with": "name: release-files path: release"},
    {"name": "check the files against their checksums", "id": "files",
     "env": f"VERSION: ${{{{ needs.verify.outputs.version }}}} SUMS: {SUMS_FROM_VERIFY}",
     "run": 'version="$VERSION" [ -n "$SUMS" ] && [ "$(cat release/SHA256SUMS)" = "$SUMS" ] || '
            '{ echo "the release-files artifact does not hold the list verify made"; exit 1; } '
            "(cd release && sha256sum -c SHA256SUMS) "
            'echo "jar=release/repository/io/github/zeuspizza/yoriwake-gradle-plugin/$version/'
            'yoriwake-gradle-plugin-$version.jar" >> "$GITHUB_OUTPUT" '
            'echo "sbom=release/yoriwake-gradle-plugin-$version.cdx.json" >> "$GITHUB_OUTPUT"'},
    {"uses": "actions/attest", "with": "subject-checksums: release/SHA256SUMS"},
    {"uses": "actions/attest",
     "with": "subject-path: ${{ steps.files.outputs.jar }} sbom-path: ${{ steps.files.outputs.sbom }}"},
]
# The whole of the workflow outside its jobs, whose settings every job inherits: a default shell that
# drops a failure, or a variable that does, would turn every suite job green.
TOP_LEVEL = {"permissions": "contents: read", "env": "GRADLE_ACTIONS_SKIP_BUILD_RESULT_CAPTURE: 'true'"}


def _keys(lines, indent):
    """The `key: value` lines at this indent, comments left out; a value continued below its key
    (a block, a folded command, a mapping) is its lines, stripped and joined by a space. A comment
    behind a value is left out, as YAML leaves it out: `needs: a # b` needs only `a`."""
    keys, last, block = {}, None, False
    for line in lines:
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        depth = len(line) - len(line.lstrip())
        if depth == indent and (match := re.match(r"([\w-]+):(?: (.*))?$", line.strip())):
            last = match.group(1)
            # A second key of one name would hide the first; YAML refuses it, and so does this.
            keys[last] = "a key given twice" if last in keys else re.sub(r"(^|\s)#.*", "", match.group(2) or "").strip()
            block = keys[last] in (">-", "|")
            if block:
                keys[last] = ""
        elif depth > indent and last is not None:
            text = line.strip() if block else re.sub(r"\s#.*", "", line.strip())
            keys[last] = f"{keys[last]} {text}".strip()
        else:
            keys[line.strip()] = "a line no key owns"
            last = None
    return keys


def job_keys(job):
    """A job's own keys, its steps left out."""
    return _keys(job.split("\n    steps:\n", 1)[0].splitlines()[1:], 4)


def step_keys(job):
    """Each step of a job as its keys, in order."""
    return [_keys(("        " + step.removeprefix("      - ")).splitlines(), 8) for step in _steps(job)]


def suite_job_problems(name, job):
    """What lets a suite job of a rehearsal end green without its part of the suites having run on
    the files `verify` listed, or gives it more than it needs."""
    compared, downloads, builds, suite, call = SUITE_JOBS[name]
    found = []
    keys = job_keys(job)
    expected = {"needs": "verify", "if": ON_A_DISPATCH, "permissions": "contents: read", "runs-on": "ubuntu-24.04"}
    for key, value in expected.items():
        if keys.get(key) != value:
            found.append(f"`{key}: {keys.get(key)}`, not `{value}`")
    known = {*expected, "name", "timeout-minutes", "env", *(["strategy"] if suite else [])}
    if set(keys) - known:
        found.append(f"has {sorted(set(keys) - known)}, which no suite job needs")
    if not re.fullmatch(r"[1-9]\d?", keys.get("timeout-minutes", "")):
        found.append("has no time limit of its own")
    env = "VERSION: ${{ needs.verify.outputs.version }}"
    if suite:
        shards = re.fullmatch(r"fail-fast: false matrix: shard: \[([\d, ]+)\]", keys.get("strategy", ""))
        listed = [int(shard) for shard in shards.group(1).split(",")] if shards else []
        if not listed or listed != list(range(1, len(listed) + 1)):
            found.append(f"its matrix is not the shards 1..N, each to its end: {keys.get('strategy')}")
        env += f" SHARD: ${{{{ matrix.shard }}}}/{len(listed)}"
    if keys.get("env") != env:
        found.append(f"its environment is `{keys.get('env')}`, not `{env}`: another version, or another shard than its own")
    if re.search(r"secrets[.\[]|github\.token|toJSON\(", job):
        found.append("reads a secret or a token")
    steps = step_keys(job)
    uses = [step["uses"].split("@")[0] for step in steps if "uses" in step]
    if uses != list(SUITE_ACTIONS):
        found.append(f"uses {uses}, not {list(SUITE_ACTIONS)}: a cache or an artifact it reads is something another job wrote")
    for step in steps:
        action, given = step.get("uses", "").split("@")[0], step.get("with", "")
        if SUITE_ACTIONS.get(action) is not None and given != SUITE_ACTIONS[action]:
            found.append(f"gives {action} `{given}`, not `{SUITE_ACTIONS[action]}`")
        what = step.get("name") or action
        if "if" in step and (action, step["if"]) != ("actions/upload-artifact", "failure()"):
            found.append(f"`{what}` runs only `if: {step['if']}`")
        if "continue-on-error" in step and step.get("run") != "python3 .github/ci.py central-mirror":
            found.append(f"`{what}` may fail and the job still pass")
        if set(step) - {"name", "uses", "with", "run", "env", "if", "continue-on-error"}:
            found.append(f"`{what}` has {sorted(step)}")
    compare = f"python3 .github/release_reuse.py same --suite {compared}"
    commands = ["python3 .github/ci.py central-mirror",
                f"python3 .github/ci.py download-dependencies {downloads} --spread 60",
                None, compare, call]
    if suite:
        module, _, task = suite.split("/")
        commands.append(f"python3 .github/functional_shards.py ran {module}/build/test-results/{task} --suite {suite}"
                        ' --shard "$SHARD"')
    commands.append(compare)
    ran = [step for step in steps if "run" in step]
    if len(ran) != len(commands):
        found.append(f"runs {len(ran)} commands, not the {len(commands)} of a suite job")
    for step, command in zip(ran, commands):
        if command is None:
            words = step["run"].split()
            options = [word for word in words[1:] if word.startswith("-")]
            if words[0] != "./gradlew" or [w for w in words[1:] if w not in options] != builds \
                    or set(options) - {UNSHARDED, '-PreleaseVersion="$VERSION"', "--console=plain"} \
                    or '-PreleaseVersion="$VERSION"' not in options:
                found.append(f"builds with `{step['run']}`; expected {builds} at the rehearsal's version")
        elif step["run"] != command:
            found.append(f"runs `{step['run']}` where `{command}` belongs")
        given = f"SUMS: {SUMS_FROM_VERIFY}" if command == compare else None
        if step.get("env") != given:
            found.append(f"`{step.get('name')}` is given `{step.get('env')}`, not `{given}`")
    return found


# Every step of `verify`, in order: a name, or the action of a step without one. The files are built,
# listed, handed on and uploaded before anything runs a test.
VERIFY_STEPS = [
    "a rehearsal runs on a release line's candidate", "the version and its CHANGELOG section", "actions/checkout",
    "actions/setup-java", "gradle/actions/setup-gradle", "the CHANGELOG has this version's section",
    "Central's mirror first", "download the build's dependencies", "build the files a rehearsal lists",
    "did a green run test these files", "build the release files without the suites", "collect the release files",
    "hand the list to the jobs that compare with it", "the Maven Central bundle is complete", "actions/upload-artifact",
    "the docs the tests read", "build and test", "the suites ran on the files to attest"]
# The steps between the build that ships and the tests, which every event runs.
ALWAYS = VERIFY_STEPS[VERIFY_STEPS.index("build the release files without the suites"):
                      VERIFY_STEPS.index("the docs the tests read")]


def step_names(job):
    """Each step's name, or its action, or its command when it has neither."""
    return [step.get("name") or step.get("uses", "").split("@")[0] or f"`{step.get('run')}`" for step in step_keys(job)]


def verify_order_problems(verify):
    """What lets a test run before the files that ship are listed and uploaded, or a tag that tests in
    full ship other files than its tests read."""
    found = []
    steps = {step.get("name") or step.get("uses", "").split("@")[0]: step for step in step_keys(verify)}
    order = step_names(verify)
    if order != VERIFY_STEPS:
        found.append(f"`verify`'s steps are {order}; expected {VERIFY_STEPS}, the files uploaded before any test")
        return found
    for name in VERIFY_STEPS[:VERIFY_STEPS.index("actions/upload-artifact")]:
        if re.search(r"test_ci\.py|\bmvnw?\b", steps[name].get("run", "")):
            found.append(f"`verify` runs tests in `{name}`, before the files are uploaded")
    for name in ALWAYS:
        if "if" in steps[name]:
            found.append(f"`verify` runs `{name}` only `if: {steps[name]['if']}`")
    given = steps["actions/upload-artifact"].get("with")
    if given != "name: release-files path: release/ if-no-files-found: error retention-days: 30 overwrite: true":
        found.append(f"`verify` uploads with `{given}`: a re-run after a red test must replace the files, and a run "
                     "without them fail")
    compared = {"name": "the suites ran on the files to attest", "if": FULL_BUILD_IF,
                "env": "SUMS: ${{ steps.sums.outputs.sums }}",
                "run": "rm -f plugin/build/sbom/yoriwake-gradle-plugin-0.0.0-rehearsal.cdx.json "
                       "python3 .github/release_reuse.py same --suite unit "
                       "python3 .github/release_reuse.py same --suite maven"}
    if steps[compared["name"]] != compared:
        found.append(f"`verify` compares the files its full tests read by {steps[compared['name']]}; expected {compared}")
    return found


# The check each publishing job makes of the files it downloads, against `verify`'s own output; the
# signatures of the upload jobs are there too when the GitHub release is made.
HANDED_CHECK = (
    '[ -n "$SUMS" ] && [ "$(cat release/SHA256SUMS)" = "$SUMS" ] || '
    '{{ echo "the release-files artifact does not hold the list verify made"; exit 1; }} '
    "cd release sha256sum -c SHA256SUMS "
    """[ -z "$(find . -name $'*\\n*')" ] || {{ echo "a file's name holds a newline"; exit 1; }} """
    "unlisted=$(find . ! -type d ! -name '*.md5' ! -name '*.sha1' ! -name '*.sha256' ! -name '*.sha512' \\ "
    "! -name 'maven-metadata.xml*' ! -path ./SHA256SUMS{} | sed 's|^\\./||' | grep -vxF -f <(cut -c67- SHA256SUMS) || true) "
    '[ -z "$unlisted" ] || {{ echo "the artifact holds files verify did not list: $unlisted"; exit 1; }}')
KEY = r"secrets[.\[]|toJSON\("
# The keys of the jobs that build and publish: a default shell, a variable, a container or a job that may
# fail would let a refused file or a red test pass.
JOB_KEYS = {"verify": {"name", "runs-on", "permissions", "outputs"},
            "publish": {"name", "needs", "if", "runs-on", "environment"},
            "publish-maven": {"name", "needs", "if", "runs-on", "environment", "timeout-minutes"},
            "github-release": {"name", "needs", "if", "runs-on", "permissions"}}
# Every step of the publishing jobs, in order, as in VERIFY_STEPS: none replaces a file once it is compared.
UPLOAD_SETUP = ["actions/checkout", "actions/setup-java", "gradle/actions/setup-gradle", "Central's mirror first",
                "download the build's own plugins", "actions/download-artifact", "check the files against their checksums"]
PUBLISHING_STEPS = {
    "publish": [*UPLOAD_SETUP, "is this version on the Portal already", "sign", "actions/upload-artifact", "publish"],
    # And, before the release's files, the id of the deployment an earlier attempt uploaded.
    "publish-maven": [*UPLOAD_SETUP[:-2], "actions/download-artifact", *UPLOAD_SETUP[-2:],
                      "is this version on Central already", "is an earlier attempt's deployment under way",
                      "sign", "actions/upload-artifact", "bundle", "mark the upload as started", "actions/upload-artifact",
                      "upload", "actions/upload-artifact", "wait for Central"],
    "github-release": ["actions/checkout", *["actions/download-artifact"] * 3, "check the files against their checksums",
                       "create the release"]}
PUBLISHING = {"publish": "", "publish-maven": "", "github-release": " \\ ! -name '*.asc'"}


def publishing_problems(jobs):
    """What lets a publishing job sign, upload or attach files other than the ones `verify` listed."""
    found = [f"`{name}` sets {sorted(set(job_keys(jobs[name])) - keys)} for the whole job"
             for name, keys in JOB_KEYS.items() if set(job_keys(jobs[name])) - keys]
    for name, signatures in PUBLISHING.items():
        if "verify" not in re.findall(r"[\w-]+", job_keys(jobs[name]).get("needs", "")):
            found.append(f"`{name}` does not wait for `verify`, so it has no list to compare with")
        if step_names(jobs[name]) != PUBLISHING_STEPS[name]:
            found.append(f"`{name}`'s steps are {step_names(jobs[name])}; expected {PUBLISHING_STEPS[name]}")
        steps = step_keys(jobs[name])
        check = {"name": "check the files against their checksums", "env": f"SUMS: {SUMS_FROM_VERIFY}",
                 "run": HANDED_CHECK.format(signatures)}
        downloads = [i for i, step in enumerate(steps) if step.get("uses", "").startswith("actions/download-artifact@")]
        at = steps.index(check) if check in steps else -1
        if at < 0:
            found.append(f"`{name}` does not compare its files with the list `verify` handed on")
        elif not downloads or at != downloads[-1] + 1:
            found.append(f"`{name}` does not compare its files right after its last download")
        elif any(re.search(KEY, value) for step in steps[:at] for value in step.values()):
            found.append(f"`{name}` holds a key before it has compared its files")
        if any(re.search(KEY, value) for value in job_keys(jobs[name]).values()):
            found.append(f"`{name}` gives a key to every step, the ones before it compared its files too")
    return found


def attest_problems(jobs):
    """What lets a rehearsal attest files not every suite passed on, or a tag wait for a job that a
    tag skips."""
    found = []
    wanted = {"attest": (["verify"], ON_A_TAG), "attest-rehearsal": (["verify", *SUITE_JOBS], ON_A_DISPATCH)}
    for name, (needs, condition) in wanted.items():
        keys = job_keys(jobs[name])
        if keys.get("needs") != (needs[0] if len(needs) == 1 else f"[{', '.join(needs)}]"):
            found.append(f"`{name}` waits for `{keys.get('needs')}`, not for {needs}")
        # No status function: GitHub then runs the job only when each one it needs ended in success.
        if keys.get("if") != condition:
            found.append(f"`{name}` runs `if: {keys.get('if')}`, not `if: {condition}`")
        if keys.get("permissions") != ATTEST_PERMISSIONS:
            found.append(f"`{name}` has the permissions `{keys.get('permissions')}`, not `{ATTEST_PERMISSIONS}`")
        if set(keys) != {"name", "needs", "if", "runs-on", "permissions"} or keys["runs-on"] != "ubuntu-24.04":
            found.append(f"`{name}` is set up with {keys}")
        steps = [{**step, "uses": step["uses"].split("@")[0]} if "uses" in step else step for step in step_keys(jobs[name])]
        for i in range(max(len(steps), len(ATTEST_STEPS))):
            step, belongs = ((steps + [None] * 9)[i], (ATTEST_STEPS + [None] * 9)[i])
            if step != belongs:
                found.append(f"`{name}`'s step {i + 1} is {step}; expected {belongs}")
    if step_keys(jobs["attest"]) != step_keys(jobs["attest-rehearsal"]):
        found.append("`attest-rehearsal`'s steps are not `attest`'s, so a rehearsal does not try the tag's")
    return found


def handed_on_problems(verify):
    """What lets the list the suite jobs compare with be another than the one `verify` collected."""
    found = []
    if "sums: ${{ steps.sums.outputs.sums }}" not in job_keys(verify).get("outputs", ""):
        found.append("`verify` does not hand its SHA256SUMS on as an output")
    steps = step_keys(verify)
    names = [step.get("name") for step in steps]
    collected = names.index("collect the release files") if "collect the release files" in names else -2
    ids = [i for i, step in enumerate(steps) if step.get("id") == "sums"]
    if ids != [collected + 1]:
        found.append("`verify` does not hand its list on in the step after the one that collects it")
    elif set(steps[ids[0]]) != {"name", "id", "run"} or steps[ids[0]]["run"] != (
            '{ echo "sums<<END_OF_SHA256SUMS" cat release/SHA256SUMS echo "END_OF_SHA256SUMS" } >> "$GITHUB_OUTPUT"'):
        found.append(f"`verify` hands on something else than the collected SHA256SUMS: {steps[ids[0]]}")
    return found


def release_problems(text):
    """What makes a release ship bytes other than the tested ones, or hand a key or an attesting
    token to a runner that does not need it."""
    found = []
    header = text.split("\njobs:\n", 1)[0]
    if re.search(r"id-token:|attestations:|contents:\s*write|write-all|secrets\.", header):
        found.append("the workflow-level permissions grant more than `contents: read`, which every job inherits")
    top = _keys(text.splitlines(), 0)
    if set(top) != {"name", "on", "jobs", *TOP_LEVEL}:
        found.append(f"it sets {sorted(set(top) - {'name', 'on', 'jobs', *TOP_LEVEL})} for every job")
    for key, value in TOP_LEVEL.items():
        if top.get(key) != value:
            found.append(f"every job inherits `{key}: {top.get(key)}`, not `{value}`")
    # A tag push releases and a dispatch rehearses; any other trigger would run this file's attesting
    # job on code no maintainer chose, a pull request's above all.
    triggers = re.search(r"^on:\n((?:  [^\n]*\n|\n)*)", text, re.MULTILINE)
    named = re.findall(r"^  ([a-z_]+):", triggers.group(1), re.MULTILINE) if triggers else []
    if sorted(named) != ["push", "workflow_dispatch"]:
        found.append(f"it runs on {named}; only a `v*` tag push and a dispatch may start it "
                     "(never pull_request, pull_request_target, workflow_call or schedule)")
    elif not re.search(r"^  push:\n    tags: \['v\*'\]\n(?!    )", triggers.group(1), re.MULTILINE):
        found.append("a push other than of a `v*` tag starts it")
    jobs = release_jobs(text)
    expected_jobs = ["verify", *SUITE_JOBS, "attest", "attest-rehearsal", "publish", "publish-maven", "github-release"]
    for name in expected_jobs:
        if name not in jobs:
            found.append(f"no `{name}` job")
    # Read without `release_jobs`, whose pattern takes a job with another name for a part of the one before.
    for name in re.findall(r"^  ([^\s#][^\n]*?) *:", text.split("\njobs:\n", 1)[1], re.MULTILINE):
        if name not in expected_jobs:
            found.append(f"a job `{name}` that nothing here checks")
    if found:
        return found
    allowed = {
        "verify": [REHEARSAL_FILES, RELEASE_ONLY, ["build", ":maven:functionalTest"]],
        "publish": [[":plugin:signReleaseRepository"], [":plugin:publishReleaseRepository"]],
        "attest": [],
        "attest-rehearsal": [],
        **{name: [builds, gradle_tasks(call)[0]] for name, (_, _, builds, _, call) in SUITE_JOBS.items()},
        "publish-maven": [[":plugin:signReleaseRepository"]],
        "github-release": [],
    }
    # Each upload job signs what it uploads, and holds only its own registry's credential.
    keys = {"publish": {"SIGNING_KEY", "SIGNING_PASSWORD", "GRADLE_PUBLISH_KEY", "GRADLE_PUBLISH_SECRET"},
            "publish-maven": {"SIGNING_KEY", "SIGNING_PASSWORD", "CENTRAL_USERNAME", "CENTRAL_PASSWORD"}}
    for name, job in jobs.items():
        if gradle_tasks(job) != allowed.get(name, []):
            found.append(f"`{name}` runs Gradle tasks {gradle_tasks(job)}; expected {allowed.get(name, [])}")
        read = set(re.findall(r"secrets\.(?!GITHUB_TOKEN)(\w+)", job))
        if read and (name not in keys or not read <= keys[name]):
            found.append(f"`{name}` reads {sorted(read)}; only `publish` and `publish-maven` hold keys, the "
                         "Portal's key never beside Central's token")
        if name not in ("attest", "attest-rehearsal") and re.search(r"id-token:\s*write|attestations:\s*write|write-all", job):
            found.append(f"`{name}` can attest; only `attest` and `attest-rehearsal` may")
        if name != "github-release" and re.search(r"contents:\s*write", job):
            found.append(f"`{name}` can write the repository; only `github-release` may")
        if name not in ("verify", *SUITE_JOBS, "publish", "publish-maven") and "setup-gradle" in job:
            found.append(f"`{name}` sets up Gradle, and with it a cache; it runs no build")
    for name in SUITE_JOBS:
        found += [f"`{name}` {problem}" for problem in suite_job_problems(name, jobs[name])]
    found += attest_problems(jobs) + handed_on_problems(jobs["verify"])
    found += verify_order_problems(jobs["verify"]) + publishing_problems(jobs)
    # The tasks `verify` names gate the tag only when none is excluded again and a failure fails the job.
    for call in re.findall(r"\./gradlew\b[^\n]*", jobs["verify"]):
        if re.search(r"\s(?:-x|--exclude-task)\s|\|\|", call):
            found.append(f"`verify` runs `{call.strip()}`, which excludes a task or carries on past a failure")
    if any("continue-on-error" in step and step.get("run") != "python3 .github/ci.py central-mirror"
           for step in step_keys(jobs["verify"])):
        found.append("`verify` carries on past a failed step")
    if len(re.findall(r"\bgradlew?\b(?= )", re.sub(r"^\s*#.*$", "", jobs["verify"], flags=re.M))) \
            != len(gradle_tasks(jobs["verify"])):
        found.append("`verify` calls Gradle in a way whose tasks are not checked here")
    if "cache-disabled: true add-job-summary: on-failure" not in [step.get("with") for step in step_keys(jobs["verify"])]:
        found.append("`verify` may restore or save a Gradle cache")
    for name, needs in (("attest", "verify"), ("publish", "attest"), ("publish-maven", "attest"),
                        ("github-release", "publish"), ("github-release", "publish-maven")):
        line = re.search(r"^    needs: (.*)$", jobs[name], re.MULTILINE)
        if not line or needs not in re.findall(r"[\w-]+", line.group(1)):
            found.append(f"`{name}` does not wait for `{needs}`")
    for name in ("publish", "publish-maven", "github-release"):
        if not re.search(r"^    if: github\.event_name == 'push'$", jobs[name], re.MULTILINE):
            found.append(f"`{name}` is not limited to a tag push, so a rehearsal can reach it")
    verify = jobs["verify"]
    if not re.search(r"- name: a rehearsal runs on a release line's candidate\n"
                     r"        if: github\.event_name == 'workflow_dispatch'\n", verify):
        found.append("`verify`'s check of a dispatch's branch and candidate does not run on a dispatch")
    full = _named_step(verify, "build and test")
    if f"        if: {FULL_BUILD_IF}\n" not in full:
        found.append(f"`verify`'s full build does not run on exactly the tags no rehearsal vouched for "
                     f"(`if: {FULL_BUILD_IF}`)")
    if "-PreleaseVersion=0.0.0-rehearsal" not in _named_step(verify, "build the files a rehearsal lists"):
        found.append("`verify` compares files of another version than the rehearsal's")
    decision = _named_step(verify, "did a green run test these files")
    if not decision.startswith("      - name: did a green run test these files\n"
                               "        id: decision\n        if: github.event_name == 'push'\n"):
        found.append("`verify` has no decision step named `decision`, limited to a tag push")
    if "          set +e\n" not in decision or not decision.rstrip().endswith("exit 0"):
        found.append("`verify`'s decision step can fail the job; a failed lookup means the full build")
    for needed in ("head=$(git rev-parse HEAD)", 'python3 .github/release_reuse.py decide "$dir" "$RUNNER_TEMP/compared" '
                   '--head "$head"', '--repo "$GITHUB_REPOSITORY" --record "$RUNNER_TEMP/tested-by.json"'):
        if needed not in decision:
            found.append(f"`verify`'s decision step lacks `{needed}`, so its answer is not the reuse rules' about "
                         "this commit's files")
    if "\n          fetch-depth: 0\n" not in verify.split("actions/checkout@", 1)[-1].split("\n      - ", 1)[0] + "\n":
        found.append("`verify` checks out one commit, so a tag cannot see a rehearsed ancestor and what changed since")
    docs = _named_step(verify, "the docs the tests read")
    if f"        if: {DOC_TESTS_IF}\n" not in docs:
        found.append(f"`verify` reuses a rehearsal without the tests of a changed doc (`if: {DOC_TESTS_IF}`)")
    needed = '        run: python3 .github/ci.py doc-tests -- -PreleaseVersion="$VERSION"\n'
    if needed not in docs:
        found.append(f"`verify`'s run of the tests that read docs is not `{needed.strip()}`")
    collect = _named_step(verify, "collect the release files")
    if '    echo "tested-by.json"\n          } >> files' not in collect or "release_reuse.py record release/tested-by.json" not in collect:
        found.append("`verify` lists no `tested-by.json` with the files, so no attestation names the run that tested them")
    if "release/tested-by.json" not in jobs["github-release"]:
        found.append("`github-release` does not attach `tested-by.json`")
    if "is not of version $version" not in _named_step(verify, "collect the release files"):
        found.append("`verify` collects files without refusing one of another version, such as the comparison build's")
    check = verify.find("main|release/*) ;;")
    if check < 0 or check > verify.find("./gradlew build"):
        found.append("`verify` builds a dispatch without first refusing one off `main` or `release/*`")
    if '[ "$CANDIDATE" = "$GITHUB_SHA" ]' not in verify:
        found.append("`verify` does not check a dispatch runs the candidate it names")
    publish = jobs["publish"]
    if "environment: release" not in publish:
        found.append("`publish` is not bound to the `release` environment")
    if "cache-disabled: true" not in publish:
        found.append("`publish` restores a Gradle cache beside the keys")
    if publish.count('-Pyoriwake.repository="$GITHUB_WORKSPACE/release/repository"') != 2:
        found.append("`publish` does not sign and upload the downloaded repository")
    for needed in ("-Pyoriwake.sign", "ORG_GRADLE_PROJECT_signingKey"):
        if needed not in publish:
            found.append(f"`publish` lacks `{needed}`")
    kept = _uploaded(publish, "portal-signatures")
    if not kept or publish.find(kept) > publish.find(":plugin:publishReleaseRepository"):
        found.append("`publish` saves the signatures only after the upload that cannot be taken back")
    central = jobs["publish-maven"]
    if "environment: release" not in central:
        found.append("`publish-maven` is not bound to the `release` environment")
    if "cache-disabled: true" not in central:
        found.append("`publish-maven` restores a Gradle cache beside the keys")
    for needed in ("central_bundle.py", "--signed", "-Pyoriwake.sign",
                   "ORG_GRADLE_PROJECT_signingKey", '-Pyoriwake.repository="$GITHUB_WORKSPACE/release/repository"'):
        if needed not in central:
            found.append(f"`publish-maven` lacks `{needed}`, so it could upload files nobody signed or checked")
    if "--no-daemon" not in _named_step(central, "sign"):
        found.append("`publish-maven` signs with a Gradle daemon that outlives the step, beside Central's token")
    kept = _uploaded(central, "central-signatures")
    if not kept or central.find(kept) < central.find("- name: sign") or central.find(kept) > central.find("- name: upload"):
        found.append("`publish-maven` saves its signatures only after the upload that cannot be taken back")
    for name, job, artifact in (("publish", publish, "portal-signatures"), ("publish-maven", central, "central-signatures")):
        if "overwrite: true" not in _uploaded(job, artifact):
            found.append(f"a re-run of `{name}` cannot replace a failed attempt's `{artifact}`")
        if "        id: published\n" not in job:
            found.append(f"`{name}` does not first check whether its version is already published")
        after = job[job.find("        id: published\n"):].split("\n      - ")[1:]
        for step in after:
            if not re.search(r"^        if: steps\.published\.outputs\.published != 'true'( && [^|\n]*)?$", step, re.M):
                found.append(f"`{name}` runs `{step.splitlines()[0]}` on a version already published")
    # Central finds a deployment by its id alone: kept before the wait, looked up before anything is
    # signed, so a re-run neither uploads the version twice nor replaces the signatures Central received.
    looked = central.find("scripts/central_publish.py lookup central-deployment/id\n")
    keeps = [step for step in re.split(r"\n(?=      - )", central)
             if "actions/upload-artifact@" in step and re.search(r"name: central-deployment(-started)?\n", step + "\n")]
    marks = _named_step(central, "mark the upload as started")
    # Before the upload that one starts, or an upload whose answer is lost reads as none; after it, its id.
    order = [central.find(marks or "?"), central.find(keeps[0] if keeps else "?"), central.find("- name: upload\n"),
             central.rfind(keeps[-1] if keeps else "?"),
             central.find("scripts/central_publish.py wait central-deployment/id\n")]
    if len(keeps) != 2 or -1 in order or order != sorted(order) or "central_publish.py mark central-deployment/id" not in marks:
        found.append("`publish-maven` does not keep that an upload starts before it, and its id before the wait")
    elif any("overwrite: true" not in step for step in keeps) or "continue-on-error" in keeps[0] \
            or "continue-on-error: true" not in keeps[1]:
        found.append("`publish-maven` cannot replace a failed attempt's deployment id, uploads unmarked, or fails "
                     "its wait over an id")
    # Replacing an artifact deletes it first: in one of its own, the mark outlives a fault while the id is kept.
    elif [re.search(r"name: (\S+)\n", step)[1] for step in keeps] != ["central-deployment-started", "central-deployment"]:
        found.append("`publish-maven` keeps the deployment id over its mark that an upload started")
    lookup = _named_step(central, "is an earlier attempt's deployment under way")
    if "        id: deployment\n" not in lookup or not 0 < looked < central.find("- name: sign"):
        found.append("`publish-maven` signs before it looks an earlier attempt's deployment up")
    # Fetched by a pattern, which none satisfies: by name, and allowed to fail, an artifact service's
    # fault would read as no deployment and upload the version again.
    fetched = [step for step in re.split(r"\n(?=      - )", central)
               if "actions/download-artifact@" in step and "central-deployment" in step]
    if len(fetched) != 1 or "          pattern: central-deployment*\n          merge-multiple: true\n" not in fetched[0] \
            or "continue-on-error" in fetched[0]:
        found.append("`publish-maven` takes a deployment id it could not fetch for none")
    for step in [_named_step(central, name) for name in ("sign", "bundle", "upload")] + [
            marks, _uploaded(central, "central-signatures"), *keeps]:
        if " && steps.deployment.outputs.in-flight != 'true'\n" not in (step or "") + "\n":
            found.append(f"`publish-maven` runs `{(step or 'a step it lacks').splitlines()[0]}` beside a deployment "
                         "under way")
    if "in-flight" in _named_step(central, "wait for Central"):
        found.append("`publish-maven` does not wait for an earlier attempt's deployment")
    for artifact in ("portal-signatures", "central-signatures"):
        if f"name: {artifact}\n" not in jobs["github-release"]:
            found.append(f"`github-release` attaches the jars without `{artifact}`")
    if not re.search(r"      - name: the Maven Central bundle is complete\n        run: >-\n"
                     r"          python3 scripts/central_bundle\.py release/repository ", jobs["verify"]):
        found.append("`verify` does not check the Maven Central bundle, so a tag finds a refusal first")
    if "sha256sum -c SHA256SUMS" not in jobs["attest"] or "subject-checksums: release/SHA256SUMS" not in jobs["attest"]:
        found.append("`attest` does not check and attest the files `verify` listed")
    if "CHANGELOG.md" not in jobs["verify"]:
        found.append("`verify` does not check the CHANGELOG section the release notes need")
    if "contents: write" not in jobs["github-release"]:
        found.append("`github-release` cannot create the release")
    return found


def case_the_release_ships_the_tested_bytes_and_keeps_each_key_on_its_job():
    problems = 0
    with open(RELEASE, encoding="utf-8") as handle:
        for problem in release_problems(handle.read()):
            problems += fail(f"release.yml: {problem}")
    return problems


def case_a_release_that_rebuilds_or_spreads_a_key_is_reported():
    problems = 0
    with open(RELEASE, encoding="utf-8") as handle:
        text = handle.read()
    mutants = {
        "publish rebuilds": text.replace(
            "./gradlew :plugin:publishReleaseRepository", "./gradlew :plugin:shadowJar :plugin:publishReleaseRepository"),
        "verify holds a key": text.replace(
            "      - name: build and test\n",
            "      - name: build and test\n        env:\n          K: ${{ secrets.SIGNING_KEY }}\n", 1),
        "publish can attest": text.replace(
            "    environment: release\n",
            "    environment: release\n    permissions:\n      id-token: write\n", 1),
        "every job can attest": text.replace(
            "permissions:\n  contents: read\n", "permissions:\n  contents: read\n  id-token: write\n", 1),
        "publish unsigned": text.replace("-Pyoriwake.sign\n", "\n").replace("-Pyoriwake.sign ", ""),
        "publish uploads its own build": (lambda at: text[:at] + text[at:].replace(
            "$GITHUB_WORKSPACE/release/repository", "$GITHUB_WORKSPACE/plugin/build/local-repository", 1))(
            text.find(":plugin:publishReleaseRepository")),
        "Central signs its own build": (lambda at: text[:at] + text[at:].replace(
            "$GITHUB_WORKSPACE/release/repository", "$GITHUB_WORKSPACE/plugin/build/local-repository", 1))(
            text.find("  publish-maven:\n")),
        "publish skips the attestation": text.replace("    needs: [verify, attest]\n", "    needs: verify\n", 1),
        "publish restores a cache": text.replace("cache-disabled: true", "cache-read-only: true", 1),
        "a pull request starts it": text.replace("on:\n", "on:\n  pull_request:\n", 1),
        "a fork's pull request starts it": text.replace("on:\n", "on:\n  pull_request_target:\n", 1),
        "a branch push starts it": text.replace("    tags: ['v*']\n", "    branches: [main]\n", 1),
        "a branch push beside the tag starts it": text.replace(
            "    tags: ['v*']\n", "    tags: ['v*']\n    branches: [main]\n", 1),
        "a rehearsal skips its own check": text.replace(
            "        if: github.event_name == 'workflow_dispatch'\n", "        if: false\n", 1),
        "a rehearsal publishes": text.replace(
            "    needs: [verify, attest]\n    if: github.event_name == 'push'\n", "    needs: [verify, attest]\n", 1),
        "a rehearsal on a tag ref publishes": text.replace(
            "    needs: [verify, attest]\n    if: github.event_name == 'push'\n",
            "    needs: [verify, attest]\n    if: startsWith(github.ref, 'refs/tags/v')\n", 1),
        "a rehearsal uploads to Central": (lambda at: text[:at] + text[at:].replace(
            "    needs: [verify, attest]\n    if: github.event_name == 'push'\n", "    needs: [verify, attest]\n", 1))(
            text.find("  publish-maven:\n")),
        "a rehearsal makes a GitHub release": text.replace(
            "    needs: [verify, publish, publish-maven]\n    if: github.event_name == 'push'\n",
            "    needs: [verify, publish, publish-maven]\n", 1),
        "the GitHub release skips Central": text.replace(
            "    needs: [verify, publish, publish-maven]\n", "    needs: [verify, publish]\n", 1),
        "Central's job holds the Portal key": text.replace(
            "          CENTRAL_PASSWORD: ${{ secrets.CENTRAL_PASSWORD }}\n",
            "          CENTRAL_PASSWORD: ${{ secrets.CENTRAL_PASSWORD }}\n          K: ${{ secrets.GRADLE_PUBLISH_KEY }}\n", 1),
        "the Portal's job holds Central's token": text.replace(
            "          GRADLE_PUBLISH_KEY: ${{ secrets.GRADLE_PUBLISH_KEY }}\n",
            "          GRADLE_PUBLISH_KEY: ${{ secrets.GRADLE_PUBLISH_KEY }}\n          C: ${{ secrets.CENTRAL_PASSWORD }}\n", 1),
        "the rehearsal's bundle check is switched off": text.replace(
            "      - name: the Maven Central bundle is complete\n",
            "      - name: the Maven Central bundle is complete\n        if: false\n", 1),
        "Central gets an unsigned bundle": text.replace(" central-bundle.zip --signed", " central-bundle.zip", 1),
        "the rehearsal skips the Central bundle": text.replace(
            "      - name: the Maven Central bundle is complete\n", "      - name: nothing\n        if: false\n", 1).replace(
            "python3 scripts/central_bundle.py release/repository io.github.zeuspizza yoriwake-maven-plugin\n          \"$VERSION\"",
            "true\n          \"$VERSION\"", 1),
        "the release skips the Maven suite": text.replace(" :maven:functionalTest -PreleaseVersion", " -PreleaseVersion", 1),
        "the release excludes the Maven suite again": text.replace(
            " :maven:functionalTest -PreleaseVersion", " :maven:functionalTest -x :maven:functionalTest -PreleaseVersion", 1),
        "the release ignores a failed build": text.replace(
            ':maven:functionalTest -PreleaseVersion="$VERSION" --console=plain -I .github/progress.init.gradle\n',
            ':maven:functionalTest -PreleaseVersion="$VERSION" --console=plain -I .github/progress.init.gradle || true\n', 1),
        "a rehearsal runs anywhere": text.replace("            main|release/*) ;;\n", "", 1),
        "a rehearsal runs the suites beside the files": text.replace(
            f"        if: {FULL_BUILD_IF}\n", "        if: steps.decision.outputs.decision != 'rehearsed'\n", 1),
        "a tag no rehearsal vouched for skips its tests": text.replace(f"        if: {FULL_BUILD_IF}\n", "        if: false\n", 1),
        "the release-only build drops the SBOM check": text.replace(" :plugin:checkSbom", "", 1),
        "the decision step fails the job": text.replace("          set +e\n", "", 1),
        "the decision step stops on a red lookup": text.replace("          exit 0\n", "          test $decision = rehearsed\n", 1),
        "the decision skips the reuse rules": text.replace(
            'python3 .github/release_reuse.py decide "$dir"', 'echo decision=rehearsed >> "$GITHUB_OUTPUT" #', 1),
        "a tag checks out one commit": text.replace("          fetch-depth: 0\n", "", 1),
        "a changed doc's tests are skipped": text.replace(
            "&& steps.decision.outputs.checked_docs != 'false'", "&& steps.decision.outputs.checked_docs == 'true'", 1),
        "the doc tests leave test_ci.py's out": text.replace("ci.py doc-tests -- ", "ci.py doc-tests --gradle -- ", 1),
        "the record is not listed": text.replace('            echo "tested-by.json"\n', "", 1),
        "the record is not attached": text.replace(" release/tested-by.json\n", "\n", 1),
        "the comparison builds the release version": text.replace(
            "          -PreleaseVersion=0.0.0-rehearsal --console=plain\n", '          -PreleaseVersion="$VERSION" --console=plain\n', 1),
        "the comparison build's files reach the release": text.replace(
            '              *) echo "$file is not of version $version"; exit 1 ;;\n', "              *) ;;\n", 1),
        "Central skips the attestation": (lambda at: text[:at] + text[at:].replace("    needs: [verify, attest]\n", "    needs: verify\n", 1))(
            text.find("  publish-maven:\n")),
        "Central restores a cache": (lambda at: text[:at] + text[at:].replace("cache-disabled: true", "cache-read-only: true", 1))(
            text.find("  publish-maven:\n")),
        "Central signs under a daemon": text.replace(" --no-daemon", "", 1),
        "Central uploads unsigned": (lambda at: text[:at] + text[at:].replace(" -Pyoriwake.sign", "", 1))(
            text.find("  publish-maven:\n")),
        "the Portal keeps its signatures after the upload": (lambda step: text.replace(step, "", 1).replace(
            "\n  # Beside `publish`, on the same", step + "\n  # Beside `publish`, on the same", 1))(
            _uploaded(release_jobs(text)["publish"], "portal-signatures") + "\n"),
        "Central keeps its signatures after the upload": (lambda step: text.replace(step, "", 1).replace(
            "  # Made after the Portal", step + "\n  # Made after the Portal", 1))(
            _uploaded(release_jobs(text)["publish-maven"], "central-signatures") + "\n"),
        "the GitHub release skips the Portal's signatures": text.replace(
            "          name: portal-signatures\n          path: release/repository\n", "          name: x\n          path: x\n", 1),
        "the GitHub release skips Central's signatures": text.replace(
            "          name: central-signatures\n          path: release/repository\n", "          name: x\n          path: x\n", 1),
        "a re-run cannot replace the Portal's signatures": text.replace("          overwrite: true\n", "", 1),
        "the Portal does not check first": text.replace("        id: published\n", "", 1),
        "the Portal uploads a published version again": text.replace(
            "      - name: publish\n        if: steps.published.outputs.published != 'true'\n", "      - name: publish\n", 1),
        "Central's upload starts unmarked": (lambda step: text.replace(step, "", 1))(
            _named_step(release_jobs(text)["publish-maven"], "mark the upload as started")),
        "Central's upload starts though its mark was not kept": _in_job(
            text, "publish-maven", "        with:\n          name: central-deployment-started\n",
            "        continue-on-error: true\n        with:\n          name: central-deployment-started\n"),
        "the deployment id is kept over the mark": _in_job(
            text, "publish-maven", "          name: central-deployment-started\n", "          name: central-deployment\n"),
        "Central's deployment id is kept after the wait": (lambda step: text.replace(step, "", 1).replace(
            "      - name: mark the upload", step + "      - name: mark the upload", 1))(
            _named_step(release_jobs(text)["publish-maven"], "wait for Central")),
        "Central's deployment id is not kept": _in_job(text, "publish-maven", "name: central-deployment\n",
                                                       "name: x\n", last=True),
        "a re-run does not fetch Central's deployment id": _in_job(
            text, "publish-maven", "pattern: central-deployment*\n", "pattern: x\n"),
        "a first attempt without a deployment id fails": _in_job(
            text, "publish-maven", "          pattern: central-deployment*\n          merge-multiple: true\n",
            "          name: central-deployment\n"),
        "a deployment id that cannot be fetched counts as none": _in_job(
            text, "publish-maven", "        with:\n          pattern: central-deployment*\n",
            "        continue-on-error: true\n        with:\n          pattern: central-deployment*\n"),
        "a re-run signs before it looks its deployment up": (lambda step: text.replace(step, "", 1).replace(
            "      - name: bundle\n", step + "      - name: bundle\n", 1))(
            _named_step(release_jobs(text)["publish-maven"], "is an earlier attempt's deployment under way") + "\n"),
        **{f"a re-run runs `{name}` beside a deployment under way": _in_job(
            text, "publish-maven", f"      - name: {name}\n        if: steps.published.outputs.published != 'true' "
            "&& steps.deployment.outputs.in-flight != 'true'\n",
            f"      - name: {name}\n        if: steps.published.outputs.published != 'true'\n")
           for name in ("sign", "bundle", "upload")},
        "a re-run does not wait for a deployment under way": _in_job(
            text, "publish-maven", "      - name: wait for Central\n        if: steps.published.outputs.published != 'true'\n",
            "      - name: wait for Central\n        if: steps.published.outputs.published != 'true' "
            "&& steps.deployment.outputs.in-flight != 'true'\n"),
        "Central's upload runs whatever is published": _in_job(
            text, "publish-maven", "      - name: upload\n        if: steps.published.outputs.published != 'true' && ",
            "      - name: upload\n        if: "),
        "a rehearsal runs any commit": text.replace('[ "$CANDIDATE" = "$GITHUB_SHA" ] ||', "true ||", 1),
    }
    for what, mutant in mutants.items():
        if mutant == text:
            problems += fail(f"the mutant `{what}` changed nothing; its anchor moved")
        elif not release_problems(mutant):
            problems += fail(f"`{what}` passed the release check")
    return problems


def _in_job(text, name, old, new, last=False):
    """The workflow with `old` replaced in this job, once: its first occurrence, or its last."""
    job = release_jobs(text)[name]
    at = job.rfind(old) if last else job.find(old)
    return text if at < 0 else text.replace(job, job[:at] + new + job[at + len(old):], 1)


def case_a_rehearsal_that_attests_files_a_suite_did_not_pass_on_is_reported():
    """Each way a suite job could be green without its tests on the listed files, or the attestation
    be reached without all of them, or a suite job reach more than it needs."""
    with open(RELEASE, encoding="utf-8") as handle:
        text = handle.read()
    needs = ["verify", *SUITE_JOBS]
    listed = f"    needs: [{', '.join(needs)}]\n"
    dispatched = f"    if: {ON_A_DISPATCH}\n"
    compare = "      - name: the suite ran on the files to attest\n"
    again = "    needs: verify\n"
    mutants = {f"the attestation does not wait for {name}": _in_job(
        text, "attest-rehearsal", listed, f"    needs: [{', '.join(n for n in needs if n != name)}]\n") for name in needs}
    mutants.update({f"the attestation runs {condition}": _in_job(
        text, "attest-rehearsal", dispatched, f"    if: {condition}\n") for condition in (
        "always()", "${{ !cancelled() }}", "failure()", f"{ON_A_DISPATCH} && !cancelled()",
        f"always() && {ON_A_DISPATCH}", ON_A_TAG)})
    mutants.update({
        "the attestation runs on any event": _in_job(text, "attest-rehearsal", dispatched, ""),
        "a tag's attestation runs on a rehearsal": _in_job(text, "attest", f"    if: {ON_A_TAG}\n", ""),
        "a tag's attestation waits for a suite job": _in_job(text, "attest", again, "    needs: [verify, suite-unit]\n"),
        "the attestation's job carries on past an error": _in_job(
            text, "attest-rehearsal", dispatched, dispatched + "    continue-on-error: true\n"),
        "the attest jobs' steps differ": _in_job(
            text, "attest-rehearsal", "subject-checksums: release/SHA256SUMS", "subject-path: release/repository/**"),
        "the list of needs is a comment": _in_job(text, "attest-rehearsal", listed,
                                                  "    needs: [verify, suite-unit] # suite-gradle, suite-gradle-nine, suite-maven\n"),
        "a tag's attestation needs only a comment": _in_job(text, "attest", again, "    needs: [] # verify\n"),
        "the attestation runs on another runner": _in_job(text, "attest-rehearsal", "runs-on: ubuntu-24.04", "runs-on: self-hosted"),
        "the attestation can write packages": _in_job(
            text, "attest-rehearsal", "      id-token: write\n", "      id-token: write\n      packages: write\n"),
        "publish can write everything": _in_job(text, "publish", "    steps:\n", "    permissions: write-all\n    steps:\n"),
        **{f"both attest jobs {what}": text.replace(old, new) for what, old, new in (
            ("write another list after the check", "      # Build provenance for every listed file, in one attestation.\n",
             "      - run: sha256sum release/x > release/SHA256SUMS\n"),
            ("download the artifact again", "      # Build provenance for every listed file, in one attestation.\n",
             "      - uses: actions/download-artifact@x\n        with:\n          path: release\n"),
            ("run the check in a shell that passes", "        id: files\n", "        id: files\n        shell: 'true {0}'\n"),
            ("carry on past the check", "        id: files\n", "        id: files\n        continue-on-error: true\n"),
            ("carry on past the check, in quotes", "        id: files\n", '        id: files\n        "continue-on-error": true\n'),
            ("may skip the check", "        id: files\n", "        id: files\n        if: false\n"),
            ("attest the SBOM against every file", "subject-path: ${{ steps.files.outputs.jar }}", "subject-path: release/**"))},
        "a default shell drops every failure": text.replace(
            "\njobs:\n", "\ndefaults:\n  run:\n    shell: bash -c \"bash {0} || true\"\n\njobs:\n", 1),
        "a default shell behind the jobs": text + "\ndefaults:\n  run:\n    shell: bash -c \"bash {0} || true\"\n",
        "a variable every job inherits": text.replace(
            "  GRADLE_ACTIONS_SKIP_BUILD_RESULT_CAPTURE: 'true'\n",
            "  GRADLE_ACTIONS_SKIP_BUILD_RESULT_CAPTURE: 'true'\n  BASH_ENV: x\n", 1),
        "every job inherits the secrets": text.replace(
            "  GRADLE_ACTIONS_SKIP_BUILD_RESULT_CAPTURE: 'true'\n",
            "  GRADLE_ACTIONS_SKIP_BUILD_RESULT_CAPTURE: 'true'\n  K: ${{ toJSON(secrets) }}\n", 1),
        "`verify` tests beside the files": text.replace(
            "      - name: collect the release files\n", "      - run: sh gradlew :plugin:test\n      - name: collect the release files\n", 1),
        "`verify` restores a cache": text.replace("cache-disabled: true", "cache-read-only: true", 1),
        "a rehearsal's attest step alone differs": _in_job(
            text, "attest-rehearsal", "subject-checksums: release/SHA256SUMS", "subject-path: release/repository/**"),
        "a replaced artifact is attested": text.replace(
            '          [ -n "$SUMS" ] && [ "$(cat release/SHA256SUMS)" = "$SUMS" ] ||\n', "          true ||\n"),
        "the list is held against the artifact's own": text.replace(
            f"          SUMS: {SUMS_FROM_VERIFY}\n        run: |\n", "          SUMS: x\n        run: |\n"),
        "the list is not handed on": text.replace("      sums: ${{ steps.sums.outputs.sums }}\n", "", 1),
        "the list comes from another file": text.replace(
            "            cat release/SHA256SUMS\n            echo", "            cat plugin/build/SHA256SUMS\n            echo", 1),
        "the list is written before the files are collected": (lambda step: text.replace(step, "", 1).replace(
            "      - name: collect the release files\n", step + "      - name: collect the release files\n", 1))(
            _named_step(text, "hand the list to the jobs that compare with it")),
        # Last in the file, so that no check of the job before them sees them.
        "a job with a digit in its name": text + "\n  suite2:\n    runs-on: x\n    steps:\n      - run: true\n",
        "a job in quotes": text + "\n  'x':\n    runs-on: x\n    steps:\n      - run: true\n",
    })
    # What each of these must be reported for, so that another check's report does not stand in for it.
    reported = {
        "a job with a digit in its name": "a job `suite2` that nothing here checks",
        "a job in quotes": "a job `'x'` that nothing here checks",
        "a default shell drops every failure": "it sets ['defaults'] for every job",
        "a default shell behind the jobs": "it sets ['defaults'] for every job",
        "a variable every job inherits": "every job inherits `env:",
        "every job inherits the secrets": "every job inherits `env:",
        "publish can write everything": "`publish` can attest",
        "the attestation can write packages": "has the permissions",
        "the list of needs is a comment": "`attest-rehearsal` waits for",
        "a tag's attestation needs only a comment": "`attest` waits for",
        "a tag's attestation waits for a suite job": "`attest` waits for",
        "`verify` tests beside the files": "in a way whose tasks are not checked",
        "`verify` restores a cache": "may restore or save a Gradle cache",
        **{f"the attestation does not wait for {name}": "`attest-rehearsal` waits for" for name in needs},
        **{what: "`attest-rehearsal` runs `if:" for what in mutants if what.startswith("the attestation runs ") and "runner" not in what},
        **{what: "`attest`'s step " for what in mutants if what.startswith("both attest jobs ")},
    }
    for name, (compared, downloads, _, suite, call) in SUITE_JOBS.items():
        def edit(old, new, last=False, name=name):
            return _in_job(text, name, old, new, last)
        same = f"        run: python3 .github/release_reuse.py same --suite {compared}\n"
        steps_at = "    steps:\n"
        edits = {
            "runs on a tag": edit(dispatched, ""),
            "runs whatever `verify` said": edit(dispatched, f"    if: always() && {ON_A_DISPATCH}\n"),
            "does not wait for the files": edit(again, "    needs: []\n"),
            "may fail": edit(steps_at, "    continue-on-error: true\n" + steps_at),
            "has no time limit": edit("    timeout-minutes: 75\n", ""),
            "has a suite that may fail": edit("        run: ./gradlew", "        continue-on-error: true\n        run: ./gradlew"),
            "drops the suite's failure": edit(call + "\n", call + " || true\n"),
            "carries on past the suite's end": edit(call + "\n", call + "; true\n"),
            "runs one test": edit(call, call.replace(" -PreleaseVersion", " --tests '*A*' -PreleaseVersion")),
            "does not run its suite": edit(call, "true"),
            "does not compare after its suite": edit(_named_step(release_jobs(text)[name], compare[len("      - name: "):-1]), ""),
            "may skip the comparison": edit(compare, compare + "        if: false\n"),
            "drops the comparison's failure": edit(same, same.rstrip("\n") + " || true\n", last=True),
            "compares another suite's files": edit(f"same --suite {compared}\n", "same --suite x\n", last=True),
            "compares with a list of its own": edit(f"SUMS: {SUMS_FROM_VERIFY}", "SUMS: ${{ github.sha }}", last=True),
            "tests another version": edit('-PreleaseVersion="$VERSION"', "-PreleaseVersion=1.0.0", last=True),
            "is given another version": edit("needs.verify.outputs.version", "github.ref_name"),
            "can attest": edit("      contents: read\n", "      contents: read\n      id-token: write\n"),
            "can write a package": edit("      contents: read\n", "      contents: read\n      packages: write\n"),
            "inherits its permissions": edit("    permissions:\n      contents: read\n", ""),
            "reads a secret": edit("    env:\n", "    env:\n      K: ${{ secrets.SIGNING_KEY }}\n"),
            "reads every secret": edit("    env:\n", "    env:\n      K: ${{ toJSON(secrets) }}\n"),
            "reaches the release environment": edit(steps_at, "    environment: release\n" + steps_at),
            "leaves its token in the checkout": edit("          persist-credentials: false\n", "          fetch-depth: 1\n"),
            "checks another commit out": edit("          persist-credentials: false\n",
                                              "          persist-credentials: false\n          ref: main\n"),
            "restores a Gradle cache": edit("cache-disabled: true", "cache-read-only: true"),
            "disables its cache in a comment": edit("cache-disabled: true", "cache-disabled: false # cache-disabled: true"),
            "runs on another Gradle": edit("cache-disabled: true\n", "cache-disabled: true\n          gradle-version: nightly\n"),
            "tests under fewer JDKs": edit("    env:\n", "    env:\n      ORG_GRADLE_PROJECT_x: '21'\n"),
            "has a shell of its own": edit("        run: ./gradlew", "        shell: 'true {0}'\n        run: ./gradlew"),
            "restores Maven's": edit("          java-version: '21'\n", "          java-version: '21'\n          cache: maven\n"),
            "restores a cache": edit(steps_at, steps_at + "      - uses: actions/cache/restore@x\n        with:\n          path: y\n"),
            "downloads an artifact": edit(steps_at, steps_at + "      - uses: actions/download-artifact@x\n"),
            "runs a command of its own": edit("      - name: Central's mirror first\n",
                                              "      - run: true\n      - name: Central's mirror first\n"),
            "downloads less than it needs": edit(f"download-dependencies {downloads} ", "download-dependencies x "),
        }
        if suite:
            shards = re.search(r"        shard: \[(1, .*)\]\n", release_jobs(text)[name]).group(1)
            count = shards.count(",") + 1
            edits.update({
                "leaves a shard out": edit(f"[{shards}]", f"[{shards.rsplit(',', 1)[0]}]"),
                "leaves the first shard out": edit(f"[{shards}]", f"[{shards.split(', ', 1)[1]}]"),
                "runs one shard twice": edit(f"[{shards}]", f"[1, {shards.split(', ', 1)[1].replace('2', '1', 1)}]"),
                "cancels its other shards": edit("      fail-fast: false\n", ""),
                "excludes a shard": edit(f"[{shards}]\n", f"[{shards}]\n        exclude:\n          - shard: 1\n"),
                "counts other shards than it has": edit(f"${{{{ matrix.shard }}}}/{count}\n", f"${{{{ matrix.shard }}}}/{count + 1}\n"),
                "always is shard 1": edit(f"SHARD: ${{{{ matrix.shard }}}}/{count}\n", f"SHARD: 1/{count}\n"),
                "does not check its classes": edit(_named_step(release_jobs(text)[name],
                                                               "the shard ran each of its test classes"), ""),
                "checks another shard's classes": edit('ran {}/build'.format(suite.split("/")[0]), "ran x/build"),
                "drops the class check's failure": edit('--shard "$SHARD"\n', '--shard "$SHARD" || true\n'),
                "names no shard table": edit(" -Pyoriwake.functional.shardTable=linux", ""),
            })
        mutants.update({f"{name} {what}": mutant for what, mutant in edits.items()})
        reported.update({f"{name} {what}": f"`{name}` " for what in edits})
    problems = 0
    for what, mutant in mutants.items():
        found = release_problems(mutant)
        if mutant == text:
            problems += fail(f"the mutant `{what}` changed nothing; its anchor moved")
        elif not any(reported.get(what, "") in problem for problem in found):
            problems += fail(f"`{what}` passed the release check, or was reported for something else: {found}")
    return problems


def case_a_release_that_ships_files_verify_did_not_list_is_reported():
    """A publishing job that trusts the downloaded list, and a test that runs before the files are listed."""
    with open(RELEASE, encoding="utf-8") as handle:
        text = handle.read()
    build = "      - name: build the release files without the suites\n"
    verify = release_jobs(text)["verify"]
    after = _named_step(verify, "the suites ran on the files to attest")
    upload = _uploaded(verify, "release-files") + "\n"
    order = "the files uploaded before any test"

    def first(name):
        step = _named_step(verify, name)
        return text.replace(step, "", 1).replace(build, step + build, 1)

    mutants = {
        "the full tests run before the files are built": (first("build and test"), order),
        "the docs' tests run before the files are built": (first("the docs the tests read"), order),
        "an unnamed test before the upload": (text.replace(build, "      - run: python3 .github/test_ci.py\n" + build, 1), order),
        "the upload follows the tests": (text.replace(upload, "", 1).replace(after, after + upload, 1), order),
        "a tag that tests in full builds no files first": (
            text.replace(build, build + "        if: steps.decision.outputs.decision == 'rehearsed'\n", 1),
            "`verify` runs `build the release files without the suites` only"),
        "the full tests' files are not compared": (text.replace(after, "", 1), order),
        "the comparison leaves the Maven suite out": (
            text.replace(after, after.replace("          python3 .github/release_reuse.py same --suite maven\n", ""), 1),
            "`verify` compares"),
        "the comparison never runs": (text.replace(after, after.replace(FULL_BUILD_IF, "false"), 1), "`verify` compares"),
        "a re-run cannot replace the files": (_in_job(text, "verify", "          overwrite: true\n", ""), "`verify` uploads with"),
    }
    mutants["a test inside a step before the upload"] = (
        text.replace("          mkdir release\n", "          python3 .github/test_ci.py\n          mkdir release\n", 1),
        "`verify` runs tests in `collect the release files`")
    for name in JOB_KEYS:
        for what, added in (("may fail", "    continue-on-error: true\n"), ("has a shell that carries on",
                            "    defaults:\n      run:\n        shell: bash {0}\n"), ("sets a variable", "    env:\n      BASH_ENV: x\n"),
                            ("runs in a container", "    container: x\n")):
            mutants[f"{name} {what}"] = (_in_job(text, name, "    steps:\n", added + "    steps:\n"), f"`{name}` sets [")
    check = "      - name: check the files against their checksums\n"
    for name in PUBLISHING:
        step = _named_step(release_jobs(text)[name], "check the files against their checksums")
        download = "      - uses: actions/download-artifact@"
        needs = f"    needs: {job_keys(release_jobs(text)[name])['needs']}\n"
        listed = f"`{name}` does not compare its files with the list"
        mutants.update({
            f"{name} does not wait for verify": (
                _in_job(text, name, needs, needs.replace("verify, ", "")), f"`{name}` does not wait for `verify`"),
            f"{name} needs verify in a comment": (
                _in_job(text, name, needs, needs.replace("verify, ", "").rstrip("\n") + " # verify\n"),
                f"`{name}` does not wait for `verify`"),
            f"{name} has no comparison": (_in_job(text, name, step, ""), listed),
            f"{name} trusts the artifact's list": (
                _in_job(text, name, step, check + "        run: cd release && sha256sum -c SHA256SUMS\n"), listed),
            f"{name} may skip the comparison": (_in_job(text, name, check, check + "        if: false\n"), listed),
            f"{name} carries on past the comparison": (
                _in_job(text, name, check, check + "        continue-on-error: true\n"), listed),
            f"{name} takes a file nobody listed": (_in_job(text, name, '[ -z "$unlisted" ]', "true"), listed),
            f"{name} compares before its last download": (
                _in_job(_in_job(text, name, step, ""), name, download, step + download, last=True), "right after its last download"),
        })
        for what, added in (("a command", "      - run: gh run download 1 -n release-files -D release\n"),
                            ("another action", "      - uses: x/action-download-artifact@x\n"),
                            ("the action in quotes", "      - uses: 'actions/download-artifact@x'\n")):
            mutants[f"{name} replaces its files after the comparison by {what}"] = (
                _in_job(text, name, step, step + added), f"`{name}`'s steps are")
        if name != "github-release":
            for key in ("secrets.SIGNING_KEY", "secrets['SIGNING_KEY']", "toJSON(secrets)"):
                mutants[f"{name} holds {key} before it compares"] = (
                    _in_job(text, name, "      - name: Central's mirror first\n",
                            f"      - name: Central's mirror first\n        env:\n          K: ${{{{ {key} }}}}\n"),
                    f"`{name}` holds a key before")
            mutants[f"{name} gives every step a key"] = (
                _in_job(text, name, "    steps:\n", "    env:\n      K: ${{ secrets['SIGNING_KEY'] }}\n    steps:\n"),
                f"`{name}` gives a key to every step")
    problems = 0
    for what, (mutant, reported) in mutants.items():
        found = release_problems(mutant)
        if mutant == text:
            problems += fail(f"the mutant `{what}` changed nothing; its anchor moved")
        elif not any(reported in problem for problem in found):
            problems += fail(f"`{what}` passed the release check, or was reported for something else: {found}")
    return problems


def case_the_rehearsal_runs_the_shards_verify_runs():
    """The same tasks, counts and tables as verify.yml, so a class it places in a shard has one here;
    the unit job leaves out only the suites the shards run, and the shards are all of those."""
    problems = 0

    def shards(name):
        found = {}
        for job in _workflow_jobs(name).values():
            call = re.search(r"\./gradlew :(plugin|maven):(\w+)[^\n]* -Pyoriwake\.functional\.shardTable=(\w+)", job)
            if call:
                count = re.search(r"\$\{\{ matrix\.shard \}\}/(\d+)\s", job.split("\n    strategy:\n", 1)[1]).group(1)
                found[f"{call.group(1)}/{call.group(3)}/{call.group(2)}"] = (
                    count, re.search(r"^        shard: (.*)$", job, re.M).group(1))
        return found

    # `_workflow_jobs` reads no digit in a job's name, so verify.yml's Gradle 9 job is read apart.
    with open(os.path.join(WORKFLOWS, "verify.yml"), encoding="utf-8") as handle:
        nine = _job_block(handle.read(), "functional-gradle9-shard") or ""
    verify, release = shards("verify.yml"), shards("release.yml")
    verify["plugin/linux/functionalTestGradle9"] = (
        (re.search(r"shard=\$\{\{ matrix\.shard \}\}/(\d+)", nine) or [None, None])[1],
        (re.search(r"^        shard: (.*)$", nine, re.M) or [None, None])[1])
    if release != verify or len(release) != 3:
        problems += fail(f"release.yml shards {release}, verify.yml {verify}")
    if {suite for _, _, _, suite, _ in SUITE_JOBS.values() if suite} != set(release):
        problems += fail(f"the suites checked here are not those release.yml shards: {sorted(release)}")
    left_out = set(re.findall(r" -x (\S+)", SUITE_JOBS["suite-unit"][4]))
    if left_out != {f":{suite.split('/')[0]}:{suite.split('/')[2]}" for suite in release if suite.startswith("plugin/")}:
        problems += fail(f"the unit job leaves out {sorted(left_out)}, not the Gradle suites the shards run")
    return problems


RELEASE_LIST = ("repository/io/github/zeuspizza/yoriwake-gradle-plugin/{v}/yoriwake-gradle-plugin-{v}.jar",
                "repository/io/github/zeuspizza/yoriwake-gradle-plugin/{v}/yoriwake-gradle-plugin-{v}.module",
                "repository/io/github/zeuspizza/yoriwake/io.github.zeuspizza.yoriwake.gradle.plugin/{v}/"
                "io.github.zeuspizza.yoriwake.gradle.plugin-{v}.pom",
                "repository/io/github/zeuspizza/yoriwake-maven-plugin/{v}/yoriwake-maven-plugin-{v}.jar",
                "yoriwake-agent.jar", "yoriwake-gradle-plugin-{v}.cdx.json", "yoriwake.init.gradle.kts", "tested-by.json")


def _built_release(root, suite, version="0.0.0-rehearsal"):
    """A checkout holding what this suite's job builds and no more; the release's whole list."""
    listed = []
    for name in (part.format(v=version) for part in RELEASE_LIST):
        content = name.encode()
        listed.append(f"{hashlib.sha256(content).hexdigest()}  {name}")
        if name.startswith("repository/"):
            module = "maven" if "yoriwake-maven-plugin" in name else "plugin"
            place = {("gradle", "plugin"): "plugin/build/local-repository/", ("maven", "maven"): "maven/build/functional-repo/",
                     ("unit", module): f"{module}/build/local-repository/"}.get((suite, module))
            path = place + name[len("repository/"):] if place else ""
            paths = [path, path + ".sha256", os.path.dirname(os.path.dirname(path)) + "/maven-metadata.xml"] if place else []
        else:
            paths = {"yoriwake-agent.jar": ["plugin/build/bundled-agent/yoriwake-agent.jar"],
                     f"yoriwake-gradle-plugin-{version}.cdx.json": [f"plugin/build/sbom/{name}"]}.get(name, [])
            paths = [] if suite == "maven" else paths
        for path in paths:
            os.makedirs(os.path.dirname(os.path.join(root, path)), exist_ok=True)
            with open(os.path.join(root, path), "wb") as handle:
                handle.write(content)
    return "\n".join(listed)


def _same(root, suite, sums):
    run = subprocess.run([sys.executable, RELEASE_REUSE, "same", "--suite", suite], cwd=root, capture_output=True,
                         text=True, env={**os.environ, "SUMS": sums})
    return run.returncode, run.stdout + run.stderr


def case_a_suite_job_accepts_only_the_listed_files():
    """The files each suite reads, equal, pass; one of another hash, missing or not listed fails and is
    named, as does a list that is empty, cut or holds a file no suite was given."""
    problems = 0
    group = "io/github/zeuspizza"
    v = "0.0.0-rehearsal"
    reads = {
        "gradle": [f"plugin/build/local-repository/{group}/yoriwake-gradle-plugin/{v}/yoriwake-gradle-plugin-{v}.jar",
                   f"plugin/build/local-repository/{group}/yoriwake/io.github.zeuspizza.yoriwake.gradle.plugin/{v}/"
                   f"io.github.zeuspizza.yoriwake.gradle.plugin-{v}.pom",
                   "plugin/build/bundled-agent/yoriwake-agent.jar", f"plugin/build/sbom/yoriwake-gradle-plugin-{v}.cdx.json"],
        "maven": [f"maven/build/functional-repo/{group}/yoriwake-maven-plugin/{v}/yoriwake-maven-plugin-{v}.jar"],
    }
    reads["unit"] = reads["gradle"] + [reads["maven"][0].replace("functional-repo", "local-repository")]
    strays = {"gradle": "plugin/build/local-repository/x/new.jar", "maven": "maven/build/functional-repo/x/new.jar",
              "unit": "maven/build/local-repository/x/new.jar"}
    for suite, paths in reads.items():
        with tempfile.TemporaryDirectory() as root:
            sums = _built_release(root, suite)
            code, said = _same(root, suite, sums)
            if code:
                problems += fail(f"the {suite} suite's equal files were refused: {said}")
            for path in paths:
                with open(os.path.join(root, path), "rb") as handle:
                    content = handle.read()
                with open(os.path.join(root, path), "ab") as handle:
                    handle.write(b"x")
                changed = _same(root, suite, sums)
                os.remove(os.path.join(root, path))
                gone = _same(root, suite, sums)
                with open(os.path.join(root, path), "wb") as handle:
                    handle.write(content)
                for what, (code, said) in (("changed", changed), ("missing", gone)):
                    if not code or os.path.basename(path) not in said:
                        problems += fail(f"the {suite} suite accepted {path} {what}, or did not name it: {said}")
            os.makedirs(os.path.dirname(os.path.join(root, strays[suite])))
            open(os.path.join(root, strays[suite]), "w").close()
            code, said = _same(root, suite, sums)
            if not code or "new.jar" not in said:
                problems += fail(f"the {suite} suite accepted a file nobody listed: {said}")
            shutil.rmtree(os.path.dirname(os.path.join(root, strays[suite])))
            lines = sums.splitlines()
            for what, given in (("an empty list", ""), ("a list cut in a line", sums[:-3]), ("a line's hash cut", sums[3:]),
                                ("a blank line", sums + "\n\n" + lines[0]), ("a file listed twice", sums + "\n" + lines[0]),
                                ("a file no suite was given", sums + f"\n{'0' * 64}  notes.txt"),
                                ("a publication no suite was given", sums + f"\n{'0' * 64}  repository/{group}/other/1/other-1.jar"),
                                *((f"a list without {line[66:]}", "\n".join(l for l in lines if l != line)) for line in lines[4:])):
                code, said = _same(root, suite, given)
                if not code or "Traceback" in said:
                    problems += fail(f"the {suite} suite accepted {what}: {said}")
        with tempfile.TemporaryDirectory() as root:
            if not _same(root, suite, sums)[0]:
                problems += fail(f"the {suite} suite accepted a checkout that built nothing")
    return problems


def case_no_job_takes_files_that_verify_did_not_list():
    """The list goes through the job's output and back: the step that writes it, GitHub's reading of
    it, and each attesting and publishing job's check of the downloaded artifact against it."""
    with open(RELEASE, encoding="utf-8") as handle:
        text = handle.read()
    write = verify_step(text, "hand the list to the jobs that compare with it")
    if write is None:
        return fail("release.yml: `verify` has no step handing its list on")
    problems = 0
    with tempfile.TemporaryDirectory() as tmp:
        os.makedirs(os.path.join(tmp, "release"))
        files = {"a.jar": b"a", "b.jar": b"b"}

        def collect(contents):
            for name, content in contents.items():
                with open(os.path.join(tmp, "release", name), "wb") as handle:
                    handle.write(content)
            with open(os.path.join(tmp, "release", "SHA256SUMS"), "w", encoding="utf-8") as handle:
                handle.write("".join(f"{hashlib.sha256(c).hexdigest()}  {n}\n" for n, c in contents.items()))

        _stub(tmp, "sha256sum", "import hashlib, sys\nfor line in open(sys.argv[2]):\n    digest, name = line.split()\n"
                                "    if hashlib.sha256(open(name, 'rb').read()).hexdigest() != digest:\n        sys.exit(1)\n")
        collect(files)
        output = os.path.join(tmp, "output")
        code = _run_step(write, cwd=tmp, GITHUB_OUTPUT=output)
        with open(output, encoding="utf-8") as handle:
            handed = re.fullmatch(r"sums<<(\w+)\n(.*)\n\1\n", handle.read(), re.S)
        if code or not handed:
            return problems + fail("`verify`'s list is no output GitHub can read")
        for job in ("attest", "attest-rehearsal", *PUBLISHING):
            script = verify_step(text, "check the files against their checksums", job)

            if script is None:
                problems += fail(f"release.yml: `{job}` has no step checking the files against their checksums")
                continue

            def attests(sums):
                return _run_step(script, cwd=tmp, VERSION="9.8.7", SUMS=sums, GITHUB_OUTPUT=os.devnull,
                                 PATH=tmp + os.pathsep + os.environ["PATH"]) == 0

            collect(files)
            if not attests(handed.group(2)):
                problems += fail(f"`{job}` refuses the list as it was handed on")
            if attests(""):
                problems += fail(f"`{job}` accepts an artifact with no list to hold it against")
            with open(os.path.join(tmp, "release", "a.jar"), "wb") as handle:
                handle.write(b"other")
            if attests(handed.group(2)):
                problems += fail(f"`{job}` accepts a changed file")
            collect({**files, "a.jar": b"other"})
            if attests(handed.group(2)):
                problems += fail(f"`{job}` accepts an artifact replaced with its list")
            if job not in PUBLISHING:
                continue
            # Beside the listed files: what Gradle writes and no list names, a signature, which only the
            # GitHub release downloads, and a jar the uploads would take.
            collect(files)
            for name, taken in (("a.jar.sha1", True), ("maven-metadata.xml", True), ("a.jar.asc", job == "github-release"),
                                ("a-extra.jar", False), (".hidden.jar", False), ("SHA256SUMS.jar", False),
                                ("../a.jar\nb.jar", False)):
                path = os.path.join(tmp, "release", "repository", name)
                os.makedirs(os.path.dirname(path), exist_ok=True)
                open(path, "w").close()
                if attests(handed.group(2)) != taken:
                    problems += fail(f"`{job}` {'refuses' if taken else 'accepts'} {name} beside the listed files")
                os.remove(path)
    return problems


def verify_step(text, name, job="verify"):
    """The script of the step with this name in a job (`verify` unless named), or None."""
    step = re.search(rf"- name: {re.escape(name)}\n(?:        (?!run:).*\n)*        run: \|\n((?:          .*\n|\n)+)",
                     release_jobs(text)[job])
    return "\n".join(line[10:] for line in step.group(1).splitlines()) + "\n" if step else None


def _run_step(script, cwd=None, **env):
    return subprocess.run(["bash", "-eu", "-c", script], cwd=cwd, capture_output=True, text=True,
                          env={**os.environ, **env}).returncode


def case_a_tag_releases_its_version_and_a_dispatch_rehearses():
    """The tag branch runs only on a release, so a pull request is where it can still be seen."""
    with open(RELEASE, encoding="utf-8") as handle:
        script = verify_step(handle.read(), "the version and its CHANGELOG section")
    if script is None:
        return fail("release.yml: `verify` has no step naming the version and its CHANGELOG section")
    problems = 0
    for event, ref, version, section in (("push", "v9.8.7", "9.8.7", "## [9.8.7]"),
                                         ("workflow_dispatch", "main", "0.0.0-rehearsal", "## [Unreleased]")):
        with tempfile.TemporaryDirectory() as tmp:
            output, env = os.path.join(tmp, "output"), os.path.join(tmp, "env")
            if _run_step(script, GITHUB_EVENT_NAME=event, GITHUB_REF_NAME=ref, GITHUB_OUTPUT=output, GITHUB_ENV=env):
                problems += fail(f"the version step failed on a {event} of {ref}")
                continue
            with open(output, encoding="utf-8") as handle:
                got_output = handle.read()
            with open(env, encoding="utf-8") as handle:
                got_env = handle.read()
        if got_output != f"version={version}\n" or got_env != f"VERSION={version}\nSECTION={section}\n":
            problems += fail(f"a {event} of {ref} named {got_output!r} {got_env!r}; expected {version} and {section!r}")
    return problems


def case_a_rehearsal_runs_only_on_a_release_lines_candidate():
    with open(RELEASE, encoding="utf-8") as handle:
        script = verify_step(handle.read(), "a rehearsal runs on a release line's candidate")
    if script is None:
        return fail("release.yml: `verify` has no step checking a dispatch's branch and candidate")
    head = "a" * 40
    problems = 0
    for ref, candidate, accepted in (("main", head, True), ("release/0.4", head, True), ("feature/x", head, False),
                                     ("v0.3.0", head, False), ("main", "b" * 40, False), ("main", "", False)):
        if (_run_step(script, GITHUB_REF_NAME=ref, GITHUB_SHA=head, CANDIDATE=candidate) == 0) != accepted:
            problems += fail(f"a dispatch from {ref} naming {candidate or 'nothing'!r} was "
                             f"{'refused' if accepted else 'let through'}")
    return problems


def case_the_changelog_check_finds_exactly_the_section_it_is_given():
    with open(RELEASE, encoding="utf-8") as handle:
        script = verify_step(handle.read(), "the CHANGELOG has this version's section")
    if script is None:
        return fail("release.yml: `verify` has no step checking the CHANGELOG section")
    problems = 0
    with tempfile.TemporaryDirectory() as tmp:
        with open(os.path.join(tmp, "CHANGELOG.md"), "w", encoding="utf-8") as handle:
            handle.write("# Changelog\n\n## [Unreleased]\n\n- moved from ## [9.8.7]\n\n## [9.8.10] - 1999-01-01\n")
        for section, found in (("## [Unreleased]", True), ("## [9.8.10]", True), ("## [9.8.1]", False),
                               ("## [9.8.7]", False)):
            if (_run_step(script, cwd=tmp, SECTION=section) == 0) != found:
                problems += fail(f"the CHANGELOG check {'missed' if found else 'found'} {section!r}")
    return problems

def case_a_tag_refuses_a_fragment_left_unjoined():
    """A fragment still in changelog.d/ at the tag is an entry the release notes leave out."""
    with open(RELEASE, encoding="utf-8") as handle:
        script = verify_step(handle.read(), "the CHANGELOG has this version's section")
    if script is None:
        return fail("release.yml: `verify` has no step checking the CHANGELOG section")
    problems = 0
    for event, fragments, passes in (("push", [], True), ("push", ["README.md"], True), ("push", ["a.md"], False),
                                     ("workflow_dispatch", ["a.md"], True)):
        with tempfile.TemporaryDirectory() as tmp:
            with open(os.path.join(tmp, "CHANGELOG.md"), "w", encoding="utf-8") as handle:
                handle.write("# Changelog\n\n## [Unreleased]\n\n## [9.8.7] - 1999-01-01\n")
            if fragments:
                os.makedirs(os.path.join(tmp, "changelog.d"))
            for name in fragments:
                with open(os.path.join(tmp, "changelog.d", name), "w", encoding="utf-8") as handle:
                    handle.write("### Fixed\n\n- A fix.\n")
            if (_run_step(script, cwd=tmp, SECTION="## [9.8.7]", GITHUB_EVENT_NAME=event) == 0) != passes:
                problems += fail(f"a {event} with changelog.d/ holding {fragments} was "
                                 f"{'refused' if passes else 'let through'}")
    return problems



def _stub(directory, name, body):
    path = os.path.join(directory, name)
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(f"#!{sys.executable}\n" + body)
    os.chmod(path, 0o755)


# Answers as `gh attestation verify` does when asked, without a source digest, for this repository's
# release workflow on GitHub-hosted runners: the attestations STUB_ANSWERS holds for the file's name,
# or "no attestations found" for a name it does not hold.
STUB_GH = r"""import json, os, sys
args = sys.argv[1:]
repo = "zeuspizza/yoriwake"
def flag(name):
    return args[args.index(name) + 1] if name in args else None
if (args[:2] != ["attestation", "verify"] or flag("--repo") != repo or "--deny-self-hosted-runners" not in args
        or flag("--signer-workflow") != repo + "/.github/workflows/release.yml" or flag("--format") != "json"
        or flag("--limit") != "200"):
    sys.exit("stub asked something else: " + " ".join(args))
answers = json.load(open(os.environ["STUB_ANSWERS"]))
if answers == "down":
    sys.exit("error connecting to api.github.com")
name = os.path.basename(args[2])
if name not in answers:
    sys.exit("no attestations found for subject")
print(answers[name] if isinstance(answers[name], str) else json.dumps(answers[name]))
"""

REHEARSED_FILES = ["yoriwake-gradle-plugin-0.0.0-rehearsal.jar", f"yoriwake-gradle-plugin-0.0.0-rehearsal.pom",
                   "yoriwake-maven-plugin-0.0.0-rehearsal.jar", f"yoriwake-gradle-plugin-0.0.0-rehearsal.cdx.json",
                   "yoriwake-agent.jar"]
RELEASE_REUSE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "release_reuse.py")
CI_RULES = os.path.join(os.path.dirname(RELEASE_REUSE), "ci.py")


def _attestation(source, run=7, ref="refs/heads/main", signer=None):  # run may be any text, to forge a URI
    uri = f"https://github.com/zeuspizza/yoriwake/actions/runs/{run}/attempts/2"
    return {"verificationResult": {"signature": {"certificate": {
        "sourceRepositoryDigest": source, "buildSignerDigest": signer or source, "sourceRepositoryRef": ref,
        "runInvocationURI": uri}}}}


def _git_commit(cwd, changes, message):
    """Writes (path, text) pairs, a text of None deleting the path, and commits; returns the commit."""
    for path, text in changes:
        full = os.path.join(cwd, path)
        if text is None:
            os.remove(full)
            continue
        os.makedirs(os.path.dirname(full) or cwd, exist_ok=True)
        with open(full, "w", encoding="utf-8") as handle:
            handle.write(text)
    subprocess.run(["git", "add", "-A"], cwd=cwd, check=True)
    subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", message],
                   cwd=cwd, check=True)
    return subprocess.run(["git", "rev-parse", "HEAD"], cwd=cwd, capture_output=True, text=True, check=True).stdout.strip()


def _decide(answers, changes=(), missing=(), source=None, rules=None):
    """Runs the tag's decision step at a tagged commit H, which `changes` made from a commit R; a commit
    N beside H, off R, changes README.md alone. `answers(R, H, N)` gives the attestations of each
    compared file by name, or "down". `source` stands in for release_reuse.py, `rules` for ci.py. Returns the exit code, the output file, the summary, the log and
    the reuse record, None if there is none."""
    with open(RELEASE, encoding="utf-8") as handle:
        script = verify_step(handle.read(), "did a green run test these files")
    with tempfile.TemporaryDirectory() as tmp:
        work = os.path.join(tmp, "work")
        os.makedirs(os.path.join(work, ".github"))
        with open(os.path.join(work, ".gitignore"), "w", encoding="utf-8") as handle:
            handle.write("plugin/build/\nmaven/build/\n")
        shutil.copy(RELEASE_REUSE, os.path.join(work, ".github"))
        shutil.copy(CI_RULES, os.path.join(work, ".github"))
        for name, text in (("release_reuse.py", source), ("ci.py", rules)):
            if text is not None:
                with open(os.path.join(work, ".github", name), "w", encoding="utf-8") as handle:
                    handle.write(text)
        subprocess.run(["git", "init", "-q", "-b", "main"], cwd=work, check=True)
        r = _git_commit(work, [("README.md", "readme\n"), ("CHANGELOG.md", "log\n"), ("docs/reference.md", "ref\n"),
                               ("changelog.d/a-fix.md", "### Fixed\n\n- A fix.\n"), ("src/x.txt", "x\n")], "R")
        subprocess.run(["git", "checkout", "-q", "-b", "side"], cwd=work, check=True)
        n = _git_commit(work, [("README.md", "readme, beside\n")], "N")
        subprocess.run(["git", "checkout", "-q", "main"], cwd=work, check=True)
        h = _git_commit(work, list(changes), "H") if changes else r
        v = "0.0.0-rehearsal"
        for name in (f"plugin/build/local-repository/io/github/zeuspizza/yoriwake-gradle-plugin/{v}/yoriwake-gradle-plugin-{v}.jar",
                     f"plugin/build/local-repository/io/github/zeuspizza/yoriwake-gradle-plugin/{v}/yoriwake-gradle-plugin-{v}.pom",
                     "plugin/build/local-repository/io/github/zeuspizza/yoriwake-gradle-plugin/maven-metadata.xml",
                     f"maven/build/local-repository/io/github/zeuspizza/yoriwake-maven-plugin/{v}/yoriwake-maven-plugin-{v}.jar",
                     f"plugin/build/sbom/yoriwake-gradle-plugin-{v}.cdx.json", "plugin/build/bundled-agent/yoriwake-agent.jar"):
            if os.path.basename(name) in missing:
                continue
            os.makedirs(os.path.join(work, os.path.dirname(name)), exist_ok=True)
            with open(os.path.join(work, name), "w", encoding="utf-8") as handle:
                handle.write(name)
        bin_dir, temp = os.path.join(tmp, "bin"), os.path.join(tmp, "runner")
        os.makedirs(bin_dir)
        os.makedirs(temp)
        _stub(bin_dir, "gh", STUB_GH)
        stub_answers = os.path.join(tmp, "answers.json")
        with open(stub_answers, "w", encoding="utf-8") as handle:
            json.dump(answers(r, h, n), handle)
        output, summary = os.path.join(tmp, "output"), os.path.join(tmp, "summary")
        ran = subprocess.run(["bash", "-eu", "-c", script], cwd=work, capture_output=True, text=True,
                             env={**os.environ, "PATH": bin_dir + os.pathsep + os.environ["PATH"],
                                  "RUNNER_TEMP": temp, "GITHUB_OUTPUT": output, "GITHUB_STEP_SUMMARY": summary,
                                  "GITHUB_REPOSITORY": "zeuspizza/yoriwake", "STUB_ANSWERS": stub_answers})
        read = lambda path: open(path, encoding="utf-8").read() if os.path.exists(path) else ""
        record = os.path.join(temp, "tested-by.json")
        return (ran.returncode, read(output), read(summary), ran.stdout + ran.stderr,
                json.loads(read(record)) if os.path.exists(record) else None, (r, h, n))


def _every(commit, **kwargs):
    return {name: [_attestation(commit, **kwargs)] for name in REHEARSED_FILES}


DOCS_ONLY = [("CHANGELOG.md", "log, released\n"), ("README.md", "readme, pinned\n"), ("docs/reference.md", "ref, pinned\n"),
             ("changelog.d/a-fix.md", None)]

# What the tag decides: (what, answers, changes, missing, reused from R or H or neither, checked docs).
REUSE_SCENARIOS = (
    ("a rehearsal of the tagged commit", lambda r, h, n: _every(h), (), (), "h", "false"),
    ("a rehearsal before the release pull request's docs", lambda r, h, n: _every(r), DOCS_ONLY, (), "r", "true"),
    ("a rehearsal before a fragment's removal alone", lambda r, h, n: _every(r), [("changelog.d/a-fix.md", None)], (),
     "r", "false"),
    ("a rehearsal before llms.txt named the version", lambda r, h, n: _every(r), [("llms.txt", "pinned\n")], (), "r", "true"),
    ("a rehearsal before the README named it", lambda r, h, n: _every(r), [("README.md", "pinned\n")], (), "r", "true"),
    ("an image changed since", lambda r, h, n: _every(r), [("docs/images/a.svg", "x\n")], (), "r", "false"),
    ("a script under docs/ changed since", lambda r, h, n: _every(r), [("docs/tool.py", "x\n")], (), None, None),
    ("the nearest of two rehearsals", lambda r, h, n: {k: v + [_attestation(r, run=5)] for k, v in _every(h, run=9).items()},
     DOCS_ONLY, (), "h", "false"),
    ("a rehearsal on a release branch", lambda r, h, n: _every(r, ref="refs/heads/release/0.9"), DOCS_ONLY, (), "r", "true"),
    ("a test source changed since", lambda r, h, n: _every(r), [("src/test/XTest.kt", "x\n")], (), None, None),
    ("a workflow changed since", lambda r, h, n: _every(r), [(".github/ci.yml", "x\n"), ("README.md", "y\n")], (), None, None),
    ("a nested Markdown file changed since", lambda r, h, n: _every(r), [("src/main/resources/a.md", "x\n")], (), None, None),
    ("a file moved into docs/", lambda r, h, n: _every(r), [("src/x.txt", None), ("docs/x.txt", "x\n")], (), None, None),
    ("a file beside the changelog fragments", lambda r, h, n: _every(r), [("changelog.d/notes.txt", "x\n")], (), None, None),
    ("a run named with a line of its own", lambda r, h, n: _every(h, run="7\ndecision=rehearsed"), (), (), None, None),
    ("a path with a newline in docs/", lambda r, h, n: _every(r), [("docs/a\ndecision=rehearsed.md", "x\n")], (), None, None),
    ("a rehearsal of a commit beside the tag", lambda r, h, n: _every(n), DOCS_ONLY, (), None, None),
    ("a dispatch from a feature branch", lambda r, h, n: _every(h, ref="refs/heads/feature"), (), (), None, None),
    ("a tag run's attestations", lambda r, h, n: _every(h, ref="refs/tags/v9.8.7"), (), (), None, None),
    ("a workflow run at another commit than it built", lambda r, h, n: _every(h, signer="f" * 40), (), (), None, None),
    ("a file attested by another run than the rest",
     lambda r, h, n: {**_every(r), REHEARSED_FILES[0]: [_attestation(r, run=8)]}, DOCS_ONLY, (), None, None),
    ("a file nobody attested", lambda r, h, n: {k: v for k, v in _every(h).items() if k != REHEARSED_FILES[2]}, (), (),
     None, None),
    ("a file the comparison did not build", lambda r, h, n: _every(h), (), ("yoriwake-agent.jar",), None, None),
    ("the lookup unanswered", lambda r, h, n: "down", (), (), None, None),
    ("a lookup answering garbage", lambda r, h, n: {**_every(h), REHEARSED_FILES[1]: "not json"}, (), (), None, None),
    ("a lookup at its limit", lambda r, h, n: {**_every(h), REHEARSED_FILES[4]: [_attestation(h)] * 200}, (), (), None, None),
)


def _reuse_problems(source=None, first=False, rules=None):
    """Each scenario's failures as text, from the decision step running this source of the rules; only
    the first when `first` (a mutant needs one red scenario, and each costs a git repository)."""
    found = []
    for what, answers, changes, missing, reused, checked in REUSE_SCENARIOS:
        if first and found:
            break
        code, output, summary, log, record, (r, h, n) = _decide(answers, changes, missing, source, rules)
        if reused is None:
            if code or output != "decision=full\n" or record is not None or "Tests run in full" not in summary:
                found.append(f"{what} gave exit {code}, {output!r}, record {record}; expected the full build: {log}")
            continue
        commit = r if reused == "r" else h
        run = "https://github.com/zeuspizza/yoriwake/actions/runs/" + ("9" if what.startswith("the nearest") else "7")
        expected = f"run={run}\ncommit={commit}\nchecked_docs={checked}\ndecision=rehearsed\n"
        if code or output != expected:
            found.append(f"{what} gave exit {code} and {output!r}; expected {expected!r}: {log}")
        elif (not record or record.get("tested_by") != run or record.get("tested_commit") != commit
              or len(record.get("compared_0.0.0-rehearsal_files", {})) != len(REHEARSED_FILES)):
            found.append(f"{what}: the record does not name the run and commit: {record}")
        elif reused == "r" and set(record["changed_since_tested"]) != {p for p, _ in changes}:
            found.append(f"{what}: the record lists {record['changed_since_tested']} as changed")
        elif run not in summary:
            found.append(f"{what}: the summary does not name the run: {summary!r}")
    return found


def case_a_tag_skips_its_tests_only_when_one_green_rehearsal_tested_the_same_code():
    return sum(fail(problem) for problem in _reuse_problems())


def case_a_reuse_rule_left_out_lets_a_tag_skip_its_tests():
    with open(RELEASE_REUSE, encoding="utf-8") as handle:
        text = handle.read()
    with open(CI_RULES, encoding="utf-8") as handle:
        rules = handle.read()
    mutants = {
        "any commit": text.replace("        elif is_ancestor(commit, head):\n", "        elif True:\n", 1),
        "any branch": text.replace(" and REHEARSAL_REF.fullmatch(ref)", "", 1),
        "a workflow at another commit": text.replace(" and signer == source", "", 1),
        "any change since": text.replace("refused = [p for p in paths if not is_documentation(p)]", "refused = []", 1),
        "files vouched for by different runs": text.replace("common & pairs", "common | pairs", 1),
        "the lookup's limit": text.replace("    if len(attestations) >= LIMIT:\n", "    if False:\n", 1),
        "a failed lookup": text.replace("    except Exception as error:", "    except OSError as error:", 1),
        "the checked docs": text.replace("checked = any(p in CHECKED_DOCS | CI_DOCS for p in paths)", "checked = False", 1),
        "the documents test_ci.py reads": text.replace("CHECKED_DOCS | CI_DOCS for p", "CHECKED_DOCS for p", 1),
        "a run URI unchecked": text.replace(" and RUN.fullmatch(run)", "", 1).replace(
            'patterns = {"run": RUN,', 'patterns = {"run": re.compile(r"(?s).*"),', 1),
    }
    # What a document is, in ci.py.
    documents = {
        "any Markdown file": rules.replace('    if "/" not in path:\n        return path.endswith(".md") or path == "llms.txt"\n',
                                           '    if path.endswith(".md"):\n        return True\n', 1),
        "a control character in a path": rules.replace(" or any(ord(c) < 0x20 or ord(c) == 0x7f for c in path)", "", 1),
        "any file under docs/": rules.replace('        return path.endswith((".md",) + DOCUMENT_IMAGES)\n', "        return True\n", 1),
        "fragments of any kind": rules.replace(
            '    return path.startswith("changelog.d/") and path.count("/") == 1 and path.endswith(".md")\n',
            '    return path.startswith("changelog.d/")\n', 1),
        "llms.txt": rules.replace(' or path == "llms.txt"\n', "\n", 1),
    }
    problems = 0
    # Side by side: each mutant runs its scenarios in its own temporary repositories.
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
        caught = dict(zip(mutants, pool.map(lambda m: m != text and bool(_reuse_problems(m, first=True)),
                                            mutants.values())))
        caught.update(zip(documents, pool.map(lambda m: m != rules and bool(_reuse_problems(first=True, rules=m)),
                                              documents.values())))
    for what, mutant in {**mutants, **documents}.items():
        if mutant in (text, rules):
            problems += fail(f"the reuse mutant `{what}` changed nothing; its anchor moved")
        elif not caught[what]:
            problems += fail(f"the reuse rules without `{what}` passed every scenario")
    return problems


def case_the_release_record_names_the_run_that_tested_its_files():
    """`tested-by.json` names this run when it tested the files, and the reused rehearsal otherwise."""
    problems = 0
    head, run = "a" * 40, "https://github.com/zeuspizza/yoriwake/actions/runs/1"
    reused = {"tested_by": "https://github.com/zeuspizza/yoriwake/actions/runs/7", "tested_commit": "b" * 40,
              "changed_since_tested": ["README.md"], "compared_0.0.0-rehearsal_files": {"x.jar": "0" * 64}}
    with tempfile.TemporaryDirectory() as tmp:
        record, out = os.path.join(tmp, "reused.json"), os.path.join(tmp, "tested-by.json")
        with open(record, "w", encoding="utf-8") as handle:
            json.dump(reused, handle)
        for given, expected in (("", {"built_commit": head, "tested_by": run, "tested_commit": head,
                                      "changed_since_tested": []}),
                                (record, {"built_commit": head, **reused})):
            code = subprocess.run([sys.executable, RELEASE_REUSE, "record", out, "--head", head, "--run", run,
                                   "--reused", given], capture_output=True, text=True).returncode
            got = json.load(open(out, encoding="utf-8")) if os.path.exists(out) else None
            if code or got != expected:
                problems += fail(f"the record {'from a reused rehearsal' if given else 'of this run'} was {got}, "
                                 f"exit {code}; expected {expected}")
    return problems


# The scripts that name a checked page and whose tests need not run when it changes: the guard table and
# its tests, which every pull request runs; the script DOC_TEST_SCRIPTS' test imports; and a path given to
# a rule as an example.
NAMES_A_PAGE = {"scripts/prove_guards.py", "scripts/test_prove_guards.py", "scripts/same_build.py", "bench/test_tier.py"}
TRACKED_DOCUMENT = re.compile(r'"(?:\.\./)*((?:docs|integrations)/[^"\n]+)"'  # by a path only this repository has
                              r'|"(?:\.\./)+([^"/\n]+)"'  # or from a module's directory up to the root
                              r'|\b(?:root|rootDir|repository)(?:, |\.resolve\(|, *child *= *)"([^"\n]+)"'
                              r'|\brootProject\.(?:file|layout\.projectDirectory\.file)\("([^"\n]+)"\)')
# One of the two folders, or a directory in it, from the root: "../docs/$page", (root, "integrations/recipes"),
# ("..", "docs"). A test's own project may have a docs/ below its `root`, so there only a page put together
# counts. A last name with an extension is a file, which TRACKED_DOCUMENT follows.
PAGE_FOLDER = re.compile(r'(?:"(?:\.\./)+|\broot(?:Dir)?(?:, |\.resolve\()"(?=integrations|docs/\$)|"\.\.", ?")'
                         r'(docs|integrations)(?:/(?:[^"\n]*/)?\.?[^"/.$\n]*)?["$]')
# The same in a build script, whose copy of a folder would ship its documents. A line of a task's `inputs` copies nothing.
BUILD_FOLDER = re.compile(r'(?m)^(?![ \t]*inputs\.).*\brootProject\.(?:file|layout\.projectDirectory\.dir)\("(docs|integrations)[/"]'
                          r'(?![^"\n]*\.\w+")')


def documents_read(text, documents):
    """The tracked documents a Gradle test or build script opens, by the path it writes."""
    return {name for found in TRACKED_DOCUMENT.findall(text) for name in found if name in documents}


def pages_named(text, documents):
    """The pages a source's strings name in any way but a link: whole, by their file's name alone, or as a
    path put together below this repository's `docs/` or `integrations/`, which `documents_read` cannot follow."""
    text = re.sub(r"(?ms)^[ \t]*/\*\*.*?\*/|^[ \t]*(?://|#)[^\n]*$", "", text)
    named = {doc for doc in documents if re.search(rf'"[^"\n:# ]*(?<![\w-]){re.escape(os.path.basename(doc))}"', text)}
    return named | {f"{found}/" for found in PAGE_FOLDER.findall(text)}


def document_reader_problems(files, documents, checked=None, classes=None):
    """Where the documents and the classes ci.py lists are not those `files` (path to text) read, both
    ways: a reader left out is not run on a change to its document, and one listed that reads none is
    a list nobody can trust. A path the rules cannot follow is a reader too, unless its class is listed."""
    checked = ci.CHECKED_DOCS if checked is None else checked
    classes = ci.DOC_TEST_CLASSES if classes is None else classes
    problems, read, readers = [], set(), set()
    for path, text in sorted(files.items()):
        found = documents_read(text, documents)
        problems += [f"{path} reads {doc}, which ci.py's CHECKED_DOCS leaves out" for doc in sorted(found - checked)]
        if path.endswith(".kts"):
            problems += [f"{path} takes the folder {folder}/, whose documents ci.py says no build reads" for folder in BUILD_FOLDER.findall(text)]
            continue
        module, source_set = re.match(r"(.+)/src/(\w+)/", path).groups()
        task, name = f":{module.replace('/', ':')}:{source_set}", os.path.splitext(os.path.basename(path))[0]
        # A functional test writes projects with a docs/ of their own; that none reads a checked page is asked
        # where the job groups are. A listed class may name a page as it likes, but still write its path whole.
        if source_set != "functionalTest":
            problems += [f"{path} names {page}: when it reads the page, write the path whole, and list {name} for {task} in "
                         "ci.py's DOC_TEST_CLASSES" for page in sorted(pages_named(text, checked) - found)
                         if page.endswith("/") or name not in classes.get(task, ())]
        if not found:
            continue
        read |= found
        readers.add((task, name))
        if not functional_shards.TEST_ANNOTATION.search(text):
            problems.append(f"{path} reads {sorted(found)[0]} and holds no test, so no list can run its callers: read it in the test's own class")
        elif name not in classes.get(task, ()):
            problems.append(f"{path} reads {sorted(found)[0]}; {name} is not among {task}'s in ci.py's DOC_TEST_CLASSES")
    listed = {(task, name) for task, names in classes.items() for name in names}
    problems += [f"ci.py's DOC_TEST_CLASSES lists {name} for {task}, which reads no document" for task, name in sorted(listed - readers)]
    problems += [f"ci.py's CHECKED_DOCS lists {doc}, which no Gradle test reads" for doc in sorted(checked - read)]
    return problems


def _tracked():
    return [path for path in subprocess.run(["git", "ls-files", "-z"], cwd=REPOSITORY, capture_output=True, text=True,
                                            check=True).stdout.split("\0") if path]


def case_the_doc_tests_cover_every_doc_a_test_reads():
    """A change to a document alone, on a pull request, on main or since a tag's rehearsal, runs only the
    tests listed as reading one: each reader must be listed, and each listed one must read one."""
    problems = 0
    tracked = _tracked()
    documents = {path for path in tracked if ci.is_documentation(path)}
    files = {}
    for path in tracked:
        # A sample is a project of its own: its files name its own documents.
        if not path.startswith(("samples/", "fixtures/")) and (
                path.endswith(".gradle.kts") or re.search(r"/src/(?!main/)\w+/.*\.(?:kt|java|groovy)$", path)):
            with open(os.path.join(REPOSITORY, path), encoding="utf-8") as handle:
                files[path] = handle.read()
    problems += sum(fail(problem) for problem in document_reader_problems(files, documents))
    test = "plugin/src/test/kotlin/NewTest.kt"
    for what, more, expected in (
            ("a new test of a checked document", {test: '    @Test fun a() = File("../docs/commands.md").readText()'},
             "NewTest is not among :plugin:test's"),
            ("one through the root", {test: '    @Test fun a() = File(root, "llms.txt").readText()'}, "NewTest is not among :plugin:test's"),
            ("one that puts the path together", {test: '    @Test fun a() = File(root, "docs/$page").readText()'}, "NewTest.kt names docs/"),
            ("one that resolves the page", {test: '    @Test fun a() = File("../docs").resolve("x.md")'}, "NewTest.kt names docs/"),
            ("one that puts a coding agent's page together", {test: '    @Test fun a() = File(File("../integrations/agent-plugin"), "a.md")'},
             "NewTest.kt names integrations/"),
            ("one that lists a coding agent's pages", {test: '    @Test fun a() = File(root, "integrations/recipes").listFiles()'},
             "NewTest.kt names integrations/"),
            ("one that names a nested page by a variable", {test: '    @Test fun a() = File(root, "integrations/recipes/$page").readText()'},
             "NewTest.kt names integrations/"),
            ("one that goes up by parts", {test: '    @Test fun a() = Path.of("..", "integrations", "README.md")'}, "NewTest.kt names integrations/"),
            ("a build script that ships the folder", {"maven/build.gradle.kts": 'from(rootProject.file("integrations"))'},
             "takes the folder integrations/"),
            ("one of a coding agent's page", {test: '    @Test fun a() = File("../integrations/recipes/rules.md")'}, "NewTest is not among :plugin:test's"),
            ("one of a page there no check read", {test: '    @Test fun a() = File("../integrations/README.md")'}, "integrations/README.md, which"),
            ("one that names the page alone", {test: '    @Test fun a() = docs.resolve("reference.md")'}, "NewTest.kt names docs/reference.md"),
            ("a helper", {"plugin/src/test/kotlin/Pages.kt": 'val page = File("../docs/commands.md")'}, "Pages.kt reads docs/commands.md and holds no test"),
            ("one of a document no check read", {test: 'File(root, "docs/history.md").readText()'}, "docs/history.md, which"),
            ("one of the README", {test: 'File("../README.md").readText()'}, "README.md, which"),
            ("a functional test", {"plugin/src/functionalTest/kotlin/NewFunctionalTest.kt": '    @Test fun a() = File("../docs/reference.md")'},
             "not among :plugin:functionalTest's"),
            ("a build script's input", {"maven/build.gradle.kts": 'inputs.file(rootProject.file("CHANGELOG.md"))'}, "CHANGELOG.md, which")):
        found = document_reader_problems({**files, **more}, documents)
        if not any(expected in problem for problem in found):
            problems += fail(f"{what} was not reported: {found}")
    for what, kwargs, expected in (
            ("a listed class that reads none", {"classes": {**ci.DOC_TEST_CLASSES, ":mcp:test": ("IdleTest",)}}, "IdleTest for :mcp:test"),
            ("a listed document nothing reads", {"checked": ci.CHECKED_DOCS | {"docs/history.md"}}, "docs/history.md, which no Gradle"),
            ("a class taken off the list", {"classes": {**ci.DOC_TEST_CLASSES, ":agent:test": ()}}, "AgentContractTest is not among"),
            ("a document taken off the list", {"checked": ci.CHECKED_DOCS - {"llms.txt"}}, "llms.txt, which ci.py's")):
        found = document_reader_problems(files, documents, **kwargs)
        if not any(expected in problem for problem in found):
            problems += fail(f"{what} was not reported: {found}")
    fixture = {test: 'File(dir, "README.md").writeText("x"); captured(dir, "CHANGELOG.md" to "x")'}
    if document_reader_problems({**files, **fixture}, documents):
        problems += fail("a fixture project's own README was taken for this repository's")
    # The benchmark's and the scripts' tests run on no change to documents alone but DOC_TEST_SCRIPTS, and
    # the guard table's, which every pull request runs.
    for path in (p for p in tracked if p.startswith(("bench/", "scripts/")) and p.endswith((".py", ".sh"))):
        with open(os.path.join(REPOSITORY, path), encoding="utf-8") as handle:
            pages = pages_named(handle.read(), ci.CHECKED_DOCS)
        if pages and path not in NAMES_A_PAGE | set(ci.DOC_TEST_SCRIPTS):
            problems += fail(f"{path} names {sorted(pages)[0]}: a test that reads the page joins ci.py's DOC_TEST_SCRIPTS, and a file "
                             "that only names it NAMES_A_PAGE")
    for page in same_build.REFERENCES:
        name = os.path.relpath(page, REPOSITORY).replace(os.sep, "/")
        if name not in ci.CHECKED_DOCS or "scripts/test_same_build.py" not in ci.DOC_TEST_SCRIPTS:
            problems += fail(f"scripts/test_same_build.py reads {name}, which ci.py's lists leave out")
    return problems


# The tracked documents each case opened, as `main` runs them.
DOCUMENTS_OPENED = {}
RUNNING = [None]
# Whether `main` runs every case.
WHOLE = [False]
RAN = set()


def watch_documents():
    """Records every tracked document this process opens, with the case that opened it. A child
    process's reads are not seen: a case that hands one a document names it in DOC_TEST_CASES itself."""
    documents = {os.path.join(REPOSITORY, *path.split("/")): path for path in _tracked() if ci.is_documentation(path)}

    def opened(event, args):
        if event == "open" and RUNNING[0] and isinstance(args[0], (str, os.PathLike)):
            name = documents.get(os.path.abspath(os.fspath(args[0])))
            if name:
                DOCUMENTS_OPENED.setdefault(name, set()).add(RUNNING[0])
    sys.addaudithook(opened)


def opened_document_problems(opened, documents=None, listed=None):
    """Where ci.py's lists are not what the cases of this file opened (document to cases), both ways."""
    documents = ci.CHECKED_DOCS | ci.CI_DOCS if documents is None else documents
    listed = set(ci.DOC_TEST_CASES if listed is None else listed)
    cases = set().union(*opened.values()) if opened else set()
    return ([f"{sorted(opened[doc])[0]} reads {doc}, which ci.py's CI_DOCS leaves out" for doc in sorted(set(opened) - documents)]
            + [f"{case} reads a document; ci.py's DOC_TEST_CASES leaves it out" for case in sorted(cases - listed)]
            + [f"ci.py's DOC_TEST_CASES lists {case}, which reads no document" for case in sorted(listed - cases)]
            + [f"ci.py's CI_DOCS lists {doc}, which no case reads" for doc in sorted((ci.CI_DOCS & documents) - set(opened))])


def case_the_cases_that_read_a_document_are_listed():
    """After every other case: a change to a document alone runs in full only on the pull request that
    changes it, a tag runs the listed cases, and a document no list names runs none."""
    problems = 0
    good = {"README.md": {"case_a"}, "SECURITY.md": {"case_b"}, "docs/reference.md": {"case_c"}}
    cases = ("case_a", "case_b", "case_c")
    for what, opened, listed, expected in (
            ("the lists as they should be", good, cases, []),
            ("a document outside the lists", {**good, "docs/history.md": {"case_a"}}, cases, ["docs/history.md, which"]),
            ("a case off the list", {**good, "README.md": {"case_a", "case_d"}}, cases, ["case_d reads"]),
            ("a listed case that reads none", good, cases + ("case_e",), ["case_e, which"]),
            ("a listed document nothing reads", {k: v for k, v in good.items() if k != "SECURITY.md"}, cases[:1] + cases[2:],
             ["SECURITY.md, which no case"])):
        found = opened_document_problems(opened, listed=listed)
        if len(found) != len(expected) or not all(part in problem for part, problem in zip(expected, found)):
            problems += fail(f"{what}: {found}")
    left = {case.__name__ for case in CASES} - RAN - {"case_the_cases_that_read_a_document_are_listed"}
    if left and WHOLE[0]:
        return problems + fail(f"it runs before {sorted(left)[0]}, whose reads it would miss: it stays last in CASES")
    if left:
        print(f"  the lists are compared only after every other case: {len(left)} did not run")
        return problems
    return problems + sum(fail(problem) for problem in opened_document_problems(DOCUMENTS_OPENED))


INIT_SCRIPT = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "scripts", "yoriwake.init.gradle.kts")


def case_a_release_collects_only_its_own_versions_files():
    with open(RELEASE, encoding="utf-8") as handle:
        script = verify_step(handle.read(), "collect the release files")
    if script is None:
        return fail("release.yml: `verify` has no step collecting the release files")
    problems = 0
    for stray, accepted in ((None, True), ("0.0.0-rehearsal", False)):
        with tempfile.TemporaryDirectory() as tmp:
            versions = ["9.8.7"] + ([stray] if stray else [])
            for v in versions:
                for name in (f"plugin/build/local-repository/io/github/zeuspizza/yoriwake-gradle-plugin/{v}/yoriwake-gradle-plugin-{v}.jar",
                             f"maven/build/local-repository/io/github/zeuspizza/yoriwake-maven-plugin/{v}/yoriwake-maven-plugin-{v}-sources.jar"):
                    os.makedirs(os.path.join(tmp, os.path.dirname(name)), exist_ok=True)
                    open(os.path.join(tmp, name), "w").close()
            for name in ("plugin/build/sbom/yoriwake-gradle-plugin-9.8.7.cdx.json", "plugin/build/bundled-agent/yoriwake-agent.jar"):
                os.makedirs(os.path.join(tmp, os.path.dirname(name)), exist_ok=True)
                open(os.path.join(tmp, name), "w").close()
            bin_dir = os.path.join(tmp, "bin")
            os.makedirs(bin_dir)
            os.makedirs(os.path.join(tmp, ".github"))
            for name in ("release_reuse.py", "ci.py"):
                shutil.copy(os.path.join(os.path.dirname(RELEASE_REUSE), name), os.path.join(tmp, ".github"))
            os.makedirs(os.path.join(tmp, "scripts"))
            shutil.copy(INIT_SCRIPT, os.path.join(tmp, "scripts"))
            subprocess.run(["git", "init", "-q"], cwd=tmp, check=True)
            _git_commit(tmp, [], "c")
            _stub(bin_dir, "sha256sum", "import sys\nfor name in sys.stdin.read().split():\n    print('0' * 64 + '  ' + name)\n")
            got = _run_step(script, cwd=tmp, VERSION="9.8.7", PATH=bin_dir + os.pathsep + os.environ["PATH"],
                            DECISION="", RUNNER_TEMP=tmp, GITHUB_SERVER_URL="https://github.com",
                            GITHUB_REPOSITORY="zeuspizza/yoriwake", GITHUB_RUN_ID="1") == 0
            if got != accepted:
                problems += fail(f"files of 9.8.7{' and ' + stray if stray else ''} were "
                                 f"{'refused' if accepted else 'collected'}")
            if accepted and got:
                # The init script a trial downloads must load this release's plugin by default.
                with open(os.path.join(tmp, "release", "yoriwake.init.gradle.kts"), encoding="utf-8") as stamped:
                    if 'initScriptVersion") ?: "9.8.7"' not in stamped.read():
                        problems += fail("the released init script is not pinned to 9.8.7")
    return problems


def case_an_upload_job_re_run_after_its_registry_published_ends_green_before_signing():
    with open(RELEASE, encoding="utf-8") as handle:
        text = handle.read()
    problems = 0
    checks = (("publish", "is this version on the Portal already",
               (("https://plugins-artifacts.gradle.org/io.github.zeuspizza/x.pom", 0, True),
                ("https://repo.maven.apache.org/maven2/io/github/zeuspizza/x.pom", 0, False),
                ("", 6, False))),
              ("publish-maven", "is this version on Central already",
               (('{"published": true}', 0, True), ('{"published": false}', 0, False), ("Bad Gateway", 22, False))))
    for job, name, answers in checks:
        script = verify_step(text, name, job)
        if script is None:
            problems += fail(f"release.yml: `{job}` has no step named {name!r}")
            continue
        for answer, rc, published in answers:
            with tempfile.TemporaryDirectory() as tmp:
                _stub(tmp, "curl", f"import sys\nsys.stdout.write({answer!r})\nsys.exit({rc})\n")
                _stub(tmp, "base64", "import base64, sys\nprint(base64.b64encode(sys.stdin.buffer.read()).decode())\n")
                output = os.path.join(tmp, "output")
                code = _run_step(script, PATH=tmp + os.pathsep + os.environ["PATH"], GITHUB_OUTPUT=output,
                                 GITHUB_REF_NAME="v9.8.7", CENTRAL_USERNAME="u", CENTRAL_PASSWORD="p")
                said = open(output, encoding="utf-8").read() if os.path.exists(output) else ""
            if code or said != f"published={'true' if published else 'false'}\n":
                problems += fail(f"`{job}` read {answer!r} (curl exit {rc}) as exit {code} and {said!r}; "
                                 f"expected published={str(published).lower()}")
    return problems


def case_security_names_the_release_key():
    """The verify steps name the key releases are signed with; a placeholder there tells a user to
    trust nothing in particular."""
    path = os.path.join(os.path.dirname(WORKFLOWS), "..", "SECURITY.md")
    with open(path, encoding="utf-8") as handle:
        text = handle.read()
    if "RELEASE_KEY_FINGERPRINT" in text:
        return fail("SECURITY.md still has the release key's fingerprint as a placeholder")
    named = set(re.findall(r"`([0-9A-F]{40})`", text))
    if not named:
        return fail("SECURITY.md names no 40-hex-digit release key fingerprint")
    key = os.path.join(os.path.dirname(path), "RELEASE-KEY.asc")
    # A home of its own: suites run side by side, and each gpg creating ~/.gnupg at once fails all but one.
    with tempfile.TemporaryDirectory() as home:
        shown = subprocess.run(["gpg", "--homedir", home, "--show-keys", "--with-colons", key],
                               capture_output=True, text=True)
    published = {line.split(":")[9] for line in shown.stdout.splitlines() if line.startswith("fpr:")}
    if not published:
        return fail(f"gpg read no key from RELEASE-KEY.asc: {shown.stderr.strip()}")
    if not named <= published:
        return fail(f"SECURITY.md names {sorted(named)}, RELEASE-KEY.asc holds {sorted(published)}")
    return 0

def _sweep_plan(tier, only, arm=None, outputs=None, **inputs):
    """The `--only` arguments sweep.yml's plan step passes for these inputs, from the step itself.
    With a list for `arm`, the `--arm` it asked `sweep_corpus.py` for is appended to it, and with
    one for `outputs`, what the step handed on; `inputs` are further inputs, by the step's
    variable names."""
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        text = handle.read()
    step = re.search(r"\n      - id: plan\n(?:        [^\n]*\n)*?        run: \|\n((?:          [^\n]*\n|\n)+)", text)
    if not step:
        return None
    # Without -u: macOS's bash 3.2 reads an empty array as unbound, the runner's bash does not.
    script = "\n".join(line[10:] for line in step.group(1).splitlines()).replace("set -eu", "set -e", 1)
    with tempfile.TemporaryDirectory() as root:
        stub = os.path.join(root, "python3")
        calls = os.path.join(root, "calls")
        with open(stub, "w", encoding="utf-8") as handle:
            # Records what sweep_corpus.py was asked, and plans nothing.
            handle.write(f'#!/bin/sh\nprintf "%s\\n" "$@" > "{calls}"\necho "[]"\n')
        os.chmod(stub, 0o755)
        env = {**os.environ, "PATH": root + os.pathsep + os.environ.get("PATH", ""),
               "TIER": tier, "BASE": "", "MAJOR": "false", "ONLY": only,
               "GITHUB_OUTPUT": os.path.join(root, "output"), **inputs}
        subprocess.run(["bash", "-c", script], env=env, check=True, capture_output=True)
        with open(calls, encoding="utf-8") as handle:
            argv = handle.read().split()
        if outputs is not None:
            with open(env["GITHUB_OUTPUT"], encoding="utf-8") as handle:
                outputs.append(handle.read())
    if arm is not None and "--arm" in argv:
        arm.append(argv[argv.index("--arm") + 1])
    return argv[argv.index("--only") + 1:argv.index("--print-commands")] if "--only" in argv else []


def case_a_sweep_without_inputs_runs_the_full_arm_of_every_project():
    """A run with no inputs once planned nothing and ended green; a dispatch keeps its defaults."""
    problems = 0
    arm = []
    if _sweep_plan("", "", arm) != [] or arm != ["full"]:
        problems += fail(f"a run with no inputs asked for the {arm or 'no'} arm, not every project's full arm")
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        text = handle.read()
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        if '--factor "${FACTOR:-1.5}"' not in handle.read():
            problems += fail("sweep-project.yml: a run with no inputs passes no factor to the slicer")
    for needle, why in (
        ("  workflow_dispatch:\n", "it cannot be dispatched"),
        ("      factor: ${{ inputs.factor }}\n", "the factor does not reach the slicer"),
        ("        default: auto\n", "a dispatch's tier no longer defaults to auto"),
        ("        default: demo\n", "a dispatch's only no longer defaults to demo"),
        ("        default: '1.5'\n", "a dispatch's factor no longer defaults to 1.5"),
    ):
        if needle not in text:
            problems += fail(f"sweep.yml: {why}")
    return problems


def case_a_sweep_of_every_project_can_be_asked_for():
    """`only` defaults to the demo, which a dispatch leaving it empty gets; `all` means every project,
    and so does an empty value, which only a run without inputs (a schedule) passes."""
    problems = 0
    for only, want in (("all", []), ("demo", ["demo"]), ("okio detekt", ["okio", "detekt"]),
                       ("", [])):
        got = _sweep_plan("full", only)
        if got != want:
            problems += fail(f"only={only!r} swept {got if got else 'every project'}, not "
                             f"{want if want else 'every project'}")
    if _sweep_plan("reduced", "demo") != []:
        problems += fail("the reduced arm was restricted by only")
    return problems


def _sweep_step(text, opener):
    """A step's `run:` script from sweep.yml, runnable by macOS's bash 3.2 as by the runner's."""
    step = re.search(re.escape(opener)
                     + r"\n(?:        [^\n]*\n)*?        run: \|\n((?:          [^\n]*\n|\n)+)", text)
    script = "\n".join(line[10:] for line in step.group(1).splitlines()).replace("set -eu", "set -e", 1)
    # bash 3.2 has no mapfile; the runner's bash does.
    return ('mapfile(){ local __a=$2 __l; eval "$__a=()"; '
            'while IFS= read -r __l; do eval "$__a+=(\\"\\$__l\\")"; done; }\n' + script)


SAMPLER = os.path.join(os.path.dirname(WORKFLOWS), "..", "bench", "machine_sampler.sh")


def case_the_machine_sampler_logs_memory_disk_and_the_largest_processes():
    """What a runner shut down for want of memory or disk leaves in its job log."""
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        meminfo = os.path.join(root, "meminfo")
        with open(meminfo, "w", encoding="utf-8") as handle:
            handle.write("MemTotal: 16384000 kB\nMemAvailable: 4096000 kB\nSwapTotal: 4096000 kB\n"
                         "SwapFree: 3072000 kB\n")
        sampler = subprocess.Popen(["sh", SAMPLER, "1"], stdout=subprocess.PIPE, text=True,
                                   env={**os.environ, "MACHINE_SAMPLER_MEMINFO": meminfo})
        time.sleep(2.5)
        sampler.terminate()
        lines = sampler.communicate()[0].splitlines()
        if len(lines) < 3 or "memory total 16000M" not in lines[0]:
            problems += fail(f"the sampler printed no header and two samples: {lines}")
        for line in lines[1:]:
            if not (line.startswith("[machine] ") and "memory used 12000M available 4000M, swap used 1000M" in line
                    and re.search(r"free on / \d+M, on the workspace \d+M; largest: \S", line)):
                problems += fail(f"a sample lacks memory, swap, disk or the largest processes: {line!r}")
        tools = os.path.join(root, "bin")
        os.makedirs(tools)
        for tool in ("ps", "awk", "sort"):
            os.symlink(shutil.which(tool), os.path.join(tools, tool))
        done = subprocess.run([shutil.which("sh"), SAMPLER, "1"], capture_output=True, text=True,
                              timeout=10, env={**os.environ, "PATH": tools})
        if done.returncode != 0 or done.stdout.strip() != "[machine] not sampling: df is not on PATH":
            problems += fail(f"a sampler without df did not say so once and exit 0: {done.returncode}, {done.stdout!r}")
    return problems


def case_every_measuring_step_samples_the_machine_until_it_ends():
    problems = 0
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        text = handle.read()
    for opener in ("\n      - name: record and cut into slices",
                   "\n      - name: replay the last real commits", "\n      - name: measure this slice"):
        script = _sweep_step(text, opener)
        start = script.find("bench/machine_sampler.sh & sampler=$!")
        if start < 0 or "trap 'kill \"$sampler\" 2>/dev/null || true' EXIT" not in script \
                or start > script.find("python3 bench/"):
            problems += fail(f"sweep-project.yml:{opener.split('name: ')[1]} does not sample the machine from "
                             f"before the build until the step ends")
    return problems


GUEST_STEPS = (("sweep-project.yml", "\n      - name: record and cut into slices"),
               ("sweep-project.yml", "\n      - name: replay the last real commits"),
               ("sweep-project.yml", "\n      - name: record the isolated map"),
               ("sweep-project.yml", "\n      - name: measure this slice"),
               ("sweep-project.yml", "\n      - name: measure this slice against the isolated map"),
               ("sweep.yml", "\n      - name: sweep the controls"))


def case_no_guest_build_writes_to_the_run_page():
    """A guest's build may write its own test report to the job summary (anki-android's does, per
    test task): dozens of unlabelled tables per project. Every step that runs guests unsets the
    variable before its first build, so nothing it starts can find the file."""
    problems = 0
    texts = {}
    for workflow, opener in GUEST_STEPS:
        if workflow not in texts:
            with open(os.path.join(WORKFLOWS, workflow), encoding="utf-8") as handle:
                texts[workflow] = handle.read()
        script = _sweep_step(texts[workflow], opener)
        unset = script.find("\nunset GITHUB_STEP_SUMMARY\n")
        if unset < 0 or unset > script.find("python3 "):
            problems += fail(f"{workflow}:{opener.split('name: ')[1]} runs a build before it unsets "
                             f"GITHUB_STEP_SUMMARY")
    script = _sweep_step(texts[GUEST_STEPS[0][0]], GUEST_STEPS[0][1])
    with tempfile.TemporaryDirectory() as root:
        bench = os.path.join(root, "bench")
        os.makedirs(bench)
        with open(os.path.join(bench, "machine_sampler.sh"), "w", encoding="utf-8") as handle:
            handle.write("#!/bin/sh\n")
        os.chmod(os.path.join(bench, "machine_sampler.sh"), 0o755)
        # Each stands for a guest build: it writes a table wherever the variable points.
        for stub in ("run.py", "shard.py"):
            with open(os.path.join(bench, stub), "w", encoding="utf-8") as handle:
                handle.write(f"import os\nopen({root!r} + '/ran-{stub}', 'w').close()\n"
                             "path = os.environ.get('GITHUB_STEP_SUMMARY')\n"
                             "if path:\n    open(path, 'a').write('| Test Results |\\n')\n")
        page = os.path.join(root, "summary.md")
        open(page, "w").close()
        env = {**os.environ, "NAME": "demo", "ARGS": json.dumps(["bench/projects/demo.toml"]),
               "CHECKOUT": "checkouts/demo", "FACTOR": "1.5", "GITHUB_STEP_SUMMARY": page,
               "RUNNER_TEMP": root}
        subprocess.run(["bash", "-c", script], cwd=root, env=env, capture_output=True, text=True)
        if not os.path.exists(os.path.join(root, "ran-run.py")):
            problems += fail("the record step's script did not reach its build")
        elif os.path.getsize(page):
            problems += fail(f"a guest build in the record step wrote to the run page: "
                             f"{open(page).read()!r}")
    return problems


def case_real_commits_are_replayed_in_a_job_of_their_own_that_no_slice_waits_for():
    """The replay reverts commits in the checkout the record job uploaded, on a runner of its own:
    a fault, its timeout or a lost runner there costs that project's replay figure, never its
    slices, which wait for the record job only. A run that only replays measures no slice and is
    red when it replayed nothing."""
    problems = 0
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        project = handle.read()
    record, shard = _job(project, "record"), _job(project, "shard")
    if "commit_replay" in record or "name: replay" in record:
        problems += fail("the record job still replays commits, or uploads a replay")
    if "  replay:\n" not in project:
        problems += fail("no job replays the real commits")
        return problems
    replay = _job(project, "replay")
    # The job's own keys, read above its steps: the replay step's deeper-indented
    # `continue-on-error: true` would otherwise stand in for a deleted job-level one.
    header = replay.split("\n    steps:\n")[0] + "\n"
    for needed in ("    needs: record\n", "    if: inputs.commits != '0' && needs.record.outputs.broken != 'true'\n", "    continue-on-error: true\n",
                   "    timeout-minutes: 90\n"):
        if needed not in header:
            problems += fail(f"the replay job lacks {needed!r}")
    for needed in ("name: record-${{ fromJSON(inputs.project).project }}",
                   "path: ${{ runner.temp }}/record\n",
                   'tar -xzf "$RUNNER_TEMP/record/$NAME/state.tar.gz" -C bench',
                   "name: replay-${{ fromJSON(inputs.project).project }}",
                   "path: ${{ runner.temp }}/replay/\n"):
        if needed not in replay:
            problems += fail(f"the replay job lacks {needed!r}")
    if "needs: record\n" not in shard or "replay" in shard.split("steps:")[0].replace("replay_only", ""):
        problems += fail("a slice waits for the replay")
    step = replay[replay.index("      - name: replay the last real commits"):]
    step = step[:step.index("\n      - ", 1)]
    for needed in ("continue-on-error: true", "timeout-minutes: 80", "--publish",
                   '--out "$RUNNER_TEMP/replay/$NAME/commit-replay.json"', '--commits "${COMMITS:-8}"'):
        if needed not in step:
            problems += fail(f"the replay step lacks {needed!r}")
    if "if: needs.record.outputs.shards != '[]' && !inputs.replay_only" not in project:
        problems += fail("a run that only replays commits still measures slices")
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        text = handle.read()
    for needed in ("      commits: ${{ inputs.commits }}\n",
                   "      replay_only: ${{ inputs.replay_only }}\n"):
        if needed not in text:
            problems += fail(f"sweep.yml does not pass {needed.strip()!r} to each project")
    merge = _job_block(text, "merge")
    if not merge.index('if [ "$REPLAY_ONLY" = true ]') < merge.index("declared=()"):
        problems += fail("a run that only replays commits reaches the merge of rows it never measured")
    if 'if [ -n "$lacking" ] || [ "$drawn" = 0 ]; then' not in merge:
        problems += fail("a run that only replays commits is green with no commit drawn")
    if _sweep_plan("full", "demo", REPLAY_ONLY="true", COMMITS="8") != ["demo"]:
        problems += fail("a full-tier run that only replays commits was not planned")
    for inputs in ({"tier": "reduced", "REPLAY_ONLY": "true", "COMMITS": "8"},
                   {"tier": "full", "REPLAY_ONLY": "true", "COMMITS": "0"},
                   {"tier": "full", "REPLAY_ONLY": "false", "COMMITS": "many"}):
        try:
            _sweep_plan(inputs.pop("tier"), "demo", **inputs)
            problems += fail(f"the plan accepted {inputs}")
        except subprocess.CalledProcessError:
            pass
    return problems


def case_a_full_run_measures_each_row_against_an_isolated_map_too_and_loses_no_row_to_it():
    """The second map is recorded last in the record job, inside what the job has left, and each
    slice asks it about its rows after their shared arms: a failure of either is no failed job,
    and the merge is told of that arm and handed whatever it left. Only a full run takes it."""
    problems = 0
    for inputs, wanted in (({"tier": "full"}, "paired"), ({"tier": "full", "ISOLATED": "off"}, "off"),
                           ({"tier": "reduced"}, "off"),
                           ({"tier": "full", "REPLAY_ONLY": "true", "COMMITS": "8"}, "off")):
        wrote = []
        _sweep_plan(inputs.pop("tier"), "demo", outputs=wrote, **inputs)
        if f"isolated={wanted}\n" not in wrote[0]:
            problems += fail(f"a plan of {inputs} hands on {wrote}, not isolated={wanted}")
    try:
        _sweep_plan("full", "demo", ISOLATED="both")
        problems += fail("the plan accepted isolated=both")
    except subprocess.CalledProcessError:
        pass
    # The budget arm is off unless asked for, and only a full run that measures rows takes it.
    for inputs, wanted in (({"tier": "full"}, "off"), ({"tier": "full", "BUDGET": "paired"}, "paired"),
                           ({"tier": "reduced", "BUDGET": "paired"}, "off"),
                           ({"tier": "full", "BUDGET": "paired", "REPLAY_ONLY": "true",
                             "COMMITS": "8"}, "off")):
        wrote = []
        _sweep_plan(inputs.pop("tier"), "demo", outputs=wrote, **inputs)
        if f"budget={wanted}\n" not in wrote[0]:
            problems += fail(f"a plan of {inputs} hands on {wrote}, not budget={wanted}")
    try:
        _sweep_plan("full", "demo", BUDGET="both")
        problems += fail("the plan accepted budget=both")
    except subprocess.CalledProcessError:
        pass
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        if "      isolated: ${{ needs.plan.outputs.isolated }}\n" not in _job(handle.read(), "project"):
            problems += fail("sweep.yml does not pass the plan's isolated arm to each project")
        handle.seek(0)
        if "rm -f bench/results/sweep.json bench/results/*.isolated.json bench/results/*.budget.json\n" \
                not in handle.read():
            problems += fail("the replay of a published run would replay its isolated rows too")
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        project = handle.read()
    record, shard = _job_block(project, "record"), _job_block(project, "shard")

    def step_of(job, name):
        step = job[job.index(f"      - name: {name}\n"):]
        return step[:step.index("\n      - ", 1)]
    recording = step_of(record, "record the isolated map")
    if not record.index("name: record-${{") < record.index("name: record the isolated map"):
        problems += fail("the isolated recording runs before the shared state is uploaded")
    for needed in ("if: inputs.isolated == 'paired' && !inputs.replay_only && "
                   "steps.record.outputs.shards != '[]'", "continue-on-error: true",
                   'timeout --kill-after=60 "$left" python3 bench/run.py',
                   "--isolated-capture --recapture --capture-only",
                   '"$CHECKOUT/.gradle/yoriwake"', 'echo "recorded=true" >> "$GITHUB_OUTPUT"'):
        if needed not in recording:
            problems += fail(f"the isolated recording lacks {needed!r}")
    # The slices are told of a map that was uploaded, by an upload that cannot fail the job.
    upload = record[record.index("id: isolated-upload\n") - 200:]
    upload = upload[:upload.index("name: isolated-${{")]
    for needed in ("      - if: ${{ !cancelled() && steps.isolated.outputs.recorded == 'true' }}\n",
                   "        continue-on-error: true\n"):
        if needed not in upload:
            problems += fail(f"the isolated map's upload lacks {needed!r}")
    if "      isolated: ${{ steps.isolated-upload.outcome == 'success' }}\n" not in record:
        problems += fail("the record job does not tell its slices whether the map was uploaded")
    # The budget map is recorded over the shared one, so before the isolated recording discards
    # it, and only after the shared state is uploaded; its slices' pass comes after the isolated
    # pass's upload.
    budget = step_of(record, "record the budget map")
    if not (record.index("name: record-${{") < record.index("name: record the budget map")
            < record.index("name: record the isolated map")):
        problems += fail("the budget recording does not run between the shared upload and the "
                         "isolated recording")
    for needed in ("--isolated-budget 2x --capture-only", "continue-on-error: true"):
        if needed not in budget:
            problems += fail(f"the budget recording lacks {needed!r}")
    if "--recapture" in budget:
        problems += fail("the budget recording would discard the shared map it starts from")
    if not shard.index("name: isolated-shard-${{") < shard.index(
            "name: measure this slice against the budget map") < shard.index(
                "name: budget-shard-${{"):
        problems += fail("a slice's budget pass is not after its isolated pass's upload")
    second = step_of(shard, "measure this slice against the isolated map")
    # The shared rows are uploaded before the second pass starts, and its own after it.
    if not shard.index("name: measure this slice\n") < shard.index("name: shard-${{") < shard.index(
            "name: measure this slice against the isolated map") < shard.index(
                "name: isolated-shard-${{"):
        problems += fail("a slice's shared rows are not uploaded before its second pass")
    theirs = shard[shard.index("name: shard-${{"):shard.index(
        "name: measure this slice against the isolated map")]
    if ".isolated" in theirs:
        problems += fail("the shared rows' artifact waits for a file of the second pass")
    own = shard[shard.index("      - if: ${{ !cancelled() && steps.second.outcome == 'success' }}\n"):]
    for needed in ("        continue-on-error: true\n", "path: ${{ runner.temp }}/isolated-slice/\n"):
        if needed not in own:
            problems += fail(f"the second pass's upload lacks {needed!r}")
    for needed in ("if: needs.record.outputs.isolated == 'true' && steps.isolated.outcome == 'success'",
                   "continue-on-error: true", 'rm -rf "bench/$CHECKOUT/.gradle/yoriwake"',
                   'timeout --kill-after=60 "$left" python3 bench/run.py',
                   '--isolated-capture --pair-with "bench/logs/$NAME/$SLICE"',
                   '--accepted "bench/logs/$NAME/accepted.json" --shard "$SHARD"'):
        if needed not in second:
            problems += fail(f"a slice's second pass lacks {needed!r}")
    problems += _isolated_steps_keep_inside_their_job(project)
    for arm, files in (("paired", True), ("off", False)):
        with tempfile.TemporaryDirectory() as root:
            _recorded(root, "okio", 2, (1, 2))
            # The recording, and the second pass of one slice of two.
            kept = os.path.join(root, "downloaded", "isolated-okio", "okio")
            os.makedirs(kept)
            open(os.path.join(kept, "recording.json"), "w").close()
            passed = os.path.join(root, "downloaded", "isolated-shard-okio-1-of-2")
            os.makedirs(passed)
            open(os.path.join(passed, "shard-1-of-2.json"), "w").close()
            done = _sweep_merge(root, ("okio",), isolated=arm)
            asked = json.load(open(os.path.join(root, "merge-args")))
            art = sorted(os.listdir(os.path.join(root, "art", "okio")))
        if done.returncode or ("--isolated" in asked) is not files:
            problems += fail(f"isolated={arm}: exit {done.returncode}, merge.py asked {asked}")
        if [name for name in art if name.startswith("isolated-")] != [
                "isolated-recording.json", "isolated-shard-1-of-2.json"]:
            problems += fail(f"isolated={arm}: the merge was handed {art}")
    return problems


# Stands in for `timeout`: records what it was asked, prints STUB_PRINT, and on success leaves what
# `run.py` would; a failed run leaves its log directory when STUB_LOGS is set.
STUB_TIMEOUT = r"""import json, os, sys
root, name = os.environ["STUB_ROOT"], os.environ["NAME"]
json.dump(sys.argv[1:], open(os.path.join(root, "timeout-args"), "w"))
code = int(os.environ.get("STUB_EXIT", "0"))
if os.environ.get("STUB_PRINT"):
    print(os.environ["STUB_PRINT"])
arm = ".budget" if "--isolated-budget" in sys.argv else ".isolated"
if code != 0 and os.environ.get("STUB_LOGS"):
    logs = os.path.join("bench", "logs", name + arm)
    os.makedirs(logs, exist_ok=True)
    open(os.path.join(logs, "capture.log"), "w").close()
if code == 0:
    logs = os.path.join("bench", "logs", name + arm)
    os.makedirs(logs, exist_ok=True)
    if "--capture-only" in sys.argv:
        os.makedirs(os.path.join("bench", "results"), exist_ok=True)
        json.dump({"capture_picked_classes": 1, "capture_pick_written": True}, open(os.path.join("bench", "results", name + arm + ".json"), "w"))
        os.makedirs(os.path.join("bench", "checkouts", name, ".gradle", "yoriwake"), exist_ok=True)
    else:
        open(os.path.join(logs, "shard-1-of-2.json"), "w").close()
sys.exit(code)
"""
# Answers a step's reads of the project file: its skip of the isolated or the budget arm, else its
# build tool.
STUB_BUILD = ('import os, sys\nasked = " ".join(sys.argv)\n'
              'print(os.environ.get("STUB_SKIP", "") if "isolated_capture_skipped" in asked else '
              'os.environ.get("STUB_BUDGET_SKIP", "") if "budget_capture_skipped" in asked else '
              'os.environ.get("STUB_BUILD", "gradle"))\n')


def _isolated_step(text, opener, started_minutes_ago, capture_seconds=None, shared_seconds=None,
                   outcomes=None, **env):
    """One of the isolated or budget steps, run in a scratch checkout: `(exit, what timeout was
    asked or None, the step's outputs, the scratch root's files)`. `capture_seconds` is the shared
    recording's capture and `shared_seconds` its wall time, which the budget step reads; the arms'
    outcomes go to `outcomes`."""
    with tempfile.TemporaryDirectory() as root:
        bin_dir, temp = os.path.join(root, "bin"), os.path.join(root, "temp")
        os.makedirs(bin_dir)
        os.makedirs(os.path.join(root, "bench"))
        os.makedirs(temp)
        if shared_seconds is not None:
            with open(os.path.join(temp, "shared-seconds"), "w", encoding="utf-8") as handle:
                handle.write(f"{shared_seconds}\n")
        if capture_seconds is not None:
            os.makedirs(os.path.join(root, "bench", "results"))
            with open(os.path.join(root, "bench", "results", "okio.json"), "w", encoding="utf-8") as handle:
                json.dump({"capture_seconds": capture_seconds}, handle)
        _stub(bin_dir, "timeout", STUB_TIMEOUT)
        _stub(bin_dir, "python3", STUB_BUILD)
        _stub(os.path.join(root, "bench"), "machine_sampler.sh", "")
        # The second pass's download of the recorded map; the recording writes its own.
        if "against the isolated map" in opener:
            os.makedirs(os.path.join(temp, "isolated", "okio"))
            with tarfile.open(os.path.join(temp, "isolated", "okio", "state.tar.gz"), "w:gz"):
                pass
        for stamp in ("record-start", "slice-start"):
            with open(os.path.join(temp, stamp), "w", encoding="utf-8") as handle:
                handle.write(f"{int(time.time()) - 60 * started_minutes_ago}\n")
        output = os.path.join(root, "output")
        done = subprocess.run(
            ["bash", "-c", _sweep_step(text, opener)], cwd=root, capture_output=True, text=True,
            env={**os.environ, "PATH": bin_dir + os.pathsep + os.environ.get("PATH", ""),
                 "STUB_ROOT": root, "RUNNER_TEMP": temp, "GITHUB_OUTPUT": output, "NAME": "okio",
                 "ARGS": json.dumps(["bench/projects/okio.toml", "--recapture"]),
                 "CHECKOUT": "checkouts/okio", "SHARD": "1/2", "SLICE": "shard-1-of-2.json", **env})
        asked = None
        if os.path.exists(os.path.join(root, "timeout-args")):
            with open(os.path.join(root, "timeout-args"), encoding="utf-8") as handle:
                asked = json.load(handle)
        wrote = ""
        if os.path.exists(output):
            with open(output, encoding="utf-8") as handle:
                wrote = handle.read()
        files = sorted(os.path.relpath(os.path.join(at, name), root)
                       for top in (os.path.join("temp", "isolated-slice"),
                                   # What the recording hands on; the second pass's is its input.
                                   *(() if "against the isolated map" in opener
                                     else ("isolated", os.path.join("temp", "isolated"))))
                       for at, _, names in os.walk(os.path.join(root, top)) for name in names)
        if outcomes is not None:
            outcomes.update(_arm_outcomes(os.path.join(temp, "arms", "okio")))
    return done.returncode, asked, wrote, files


def _isolated_steps_keep_inside_their_job(project):
    """Each isolated step asks for no more than its job has left of 340 minutes, starts nothing
    with too little left, and hands on a map or a slice only when its run ended."""
    problems = 0
    recording, second = ("\n      - name: record the isolated map",
                         "\n      - name: measure this slice against the isolated map")
    whole = ["temp/isolated/okio/recording.json", "temp/isolated/okio/state.tar.gz"]
    for opener, ago, env, exits, seconds, output, files in (
            (recording, 100, {}, 0, 240 * 60, "recorded=true\n", whole),
            (recording, 335, {}, 0, None, "", []),
            (recording, 0, {"STUB_EXIT": "124"}, 0, 340 * 60, "", []),
            (recording, 0, {"STUB_EXIT": "1"}, 1, 340 * 60, "", []),
            # A failed recording hands on its logs; one its own capture limit ended is out of time.
            (recording, 0, {"STUB_EXIT": "1", "STUB_LOGS": "1"}, 1, 340 * 60, "failed_logs=true\n", []),
            (recording, 0, {"STUB_EXIT": "1", "STUB_PRINT": "  TIMED OUT: still running after 9000s; "
                            "killed."}, 0, 340 * 60, "", []),
            (recording, 0, {"STUB_BUILD": "maven"}, 0, None, "", []),
            (recording, 100, {"STUB_SKIP": "too many classes"}, 0, None, "", []),
            (second, 100, {}, 0, 240 * 60, "", ["temp/isolated-slice/shard-1-of-2.json"]),
            (second, 337, {}, 0, None, "", []),
            (second, 0, {"STUB_EXIT": "124"}, 124, 340 * 60, "", [])):
        code, asked, wrote, left = _isolated_step(project, opener, ago, **env)
        about = f"{opener.split('name: ')[1]}, {ago} minutes into its job, {env}"
        if code != exits or wrote != output or left != files:
            problems += fail(f"{about}: exit {code}, outputs {wrote!r}, files {left}")
        if (asked is None) is not (seconds is None):
            problems += fail(f"{about}: timeout was asked {asked}")
        elif asked and not (asked[0] == "--kill-after=60"
                            and seconds - 30 <= int(asked[1]) <= seconds):
            problems += fail(f"{about}: the run was given {asked[:2]}, not {seconds} s")
    # The budget recording keeps four shared recordings and ten minutes back for an isolated one
    # only when that one will run: 3000 s recorded, so 7800 s with it and the 9600 s cap without.
    budget = "\n      - name: record the budget map"
    for env, seconds in (({"ISOLATED": "paired"}, 7800), ({"ISOLATED": "off"}, 9600),
                         ({"ISOLATED": "paired", "STUB_SKIP": "too many classes"}, 9600)):
        code, asked, wrote, _ = _isolated_step(project, budget, 0, capture_seconds=3000, **env)
        if code or wrote != "picked=true\nrecorded=true\n" or not asked \
                or not seconds - 30 <= int(asked[1]) <= seconds:
            problems += fail(f"the budget recording under {env}: exit {code}, outputs {wrote!r}, "
                             f"given {asked and asked[:2]}, not {seconds} s")
    # Timed, the shared recording's build counts: junit5's 1050 s with four recordings is 10050 s,
    # where its 129 s capture gave the 0.9.0 sweep 1761 s, too few for one; with the isolated arm,
    # 340 minutes less four recordings and ten minutes, 15600 s, leave the cap whole.
    for env in ({"ISOLATED": "off"}, {"ISOLATED": "paired"}):
        code, asked, wrote, _ = _isolated_step(project, budget, 0, capture_seconds=129,
                                               shared_seconds=1050, RECORDINGS="4", **env)
        if code or not asked or not 10050 - 30 <= int(asked[1]) <= 10050:
            problems += fail(f"the budget recording after a 1050 s shared one, {env}: exit {code}, "
                             f"given {asked and asked[:2]}, not 10050 s")
    outcomes = {}
    code, asked, wrote, _ = _isolated_step(project, budget, 0, capture_seconds=3000,
                                           outcomes=outcomes, STUB_BUDGET_SKIP="too long a build")
    if code or asked is not None or wrote \
            or outcomes != {"budget": ("by-design", "skipped", "too long a build")}:
        problems += fail(f"a project that skips the budget arm: exit {code}, given {asked}, "
                         f"outputs {wrote!r}, outcomes {outcomes}")
    return problems


def case_a_sweep_project_s_slices_and_replay_install_the_record_job_s_jdk_builds():
    """The record job names each JDK build it installed, and the slices and the replay install
    those builds, in the same order: a map selected against on another build runs every test."""
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        text = handle.read()
    versions = r"          java-version: \|\n((?:            .+\n)+)"
    record = _job(text, "record")
    found = re.search(versions, record)
    if not found:
        return fail("the record job sets up no JDK")
    majors = found.group(1).split()
    problems = 0
    naming = _named_step(record, "name the JDK builds")
    if "id: jdks" not in naming or "ci.py temurin-version" not in naming \
            or f"for n in {' '.join(majors)}; do" not in naming:
        problems += fail(f"the record job does not name the build of each of {majors}: {naming}")
    for major in majors:
        if f"      jdk{major}: ${{{{ steps.jdks.outputs.jdk{major} }}}}\n" not in record:
            problems += fail(f"the record job does not hand JDK {major}'s build on")
    wanted = [f"${{{{ needs.record.outputs.jdk{major} }}}}" for major in majors]
    for job in ("shard", "replay"):
        installed = re.search(versions, _job(text, job))
        got = [line.strip() for line in installed.group(1).splitlines()] if installed else None
        if got != wanted:
            problems += fail(f"{job} installs {got}, not the record job's builds {wanted}")
    return problems


def case_the_merge_downloads_what_it_merges_and_not_the_dependencies():
    """The merge job's download takes every artifact a project's jobs leave for the merge, and
    leaves out `deps-*`, which alone fills the runner's disk, and the `failed-*` logs."""
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        merge = _job(handle.read(), "merge")
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        project = handle.read()
    found = re.search(r"download-artifact@.*\n        with:\n          pattern: '@\(([\w|]+)\)-\*'\n", merge)
    if not found:
        return fail("the merge job downloads every artifact of the run, not by a pattern")
    taken = set(found.group(1).split("|"))
    uploaded = set(re.findall(r"^          name: ([a-z-]+?)-\$\{\{", project, re.M))
    problems = 0
    for name in sorted(uploaded - {"failed-record", "failed-shard"}):
        if name.split("-")[0] not in taken:
            problems += fail(f"the merge does not download {name}-*")
    for name in ("deps", "failed"):
        if name in taken:
            problems += fail(f"the merge downloads {name}-*")
    return problems


def case_the_merge_writes_the_page_and_uploads_the_results_whenever_it_merged():
    """The page and `sweep-results` come from `merged/`, also on a run that then fails for a missing
    project, and the page never turns the run red. The per-job artifacts keep their three days."""
    problems = 0
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        text = handle.read()
    merge = _job_block(text, "merge")
    guard = "${{ !cancelled() && hashFiles('merged/**/sweep.json') != '' }}"
    replayed = "${{ !cancelled() && hashFiles('commit-replay.json') != '' }}"
    # Also on a run that only replayed commits, which merges no rows.
    either = ("${{ !cancelled() && (hashFiles('merged/**/sweep.json') != '' "
              "|| hashFiles('commit-replay.json') != '') }}")
    page = merge[merge.index("      - name: write the run page"):]
    page = page[:page.index("\n      - ", 1)]
    if f"if: {either}" not in page or "continue-on-error: true" not in page \
            or "bench/sweep_page.py merged unpacked --commit-replay commit-replay.json" not in page:
        problems += fail(f"the page step does not run sweep_page.py whenever the merge wrote results, "
                         f"without failing the run: {page}")
    if merge.count("actions/upload-artifact@") != 2:
        problems += fail("the merge job does not upload exactly two artifacts")
    else:
        first = merge.index("actions/upload-artifact@")
        uploads = (merge[merge.rindex("\n      - ", 0, first):merge.index("\n      # ", first)],
                   merge[merge.rindex("\n      - "):])
        for upload, wanted in (
                (uploads[0], (f"- if: {replayed}", "name: commit-replay", "path: commit-replay.json",
                              "overwrite: true")),
                (uploads[1], (f"- if: {guard}", "name: sweep-results", "path: merged/",
                              "overwrite: true", "if-no-files-found: error"))):
            for needed in wanted:
                if needed not in upload:
                    problems += fail(f"the {wanted[1].split(': ')[1]} upload lacks {needed!r}")
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        project = handle.read()
    for job in ("record", "shard"):
        block = _job_block(project, job)
        # The dependency pack is for the next sweep too, and keeps longer.
        packs = block.count("retention-days: 90\n")
        if block.count("retention-days: 3\n") != block.count("actions/upload-artifact@") - packs \
                or packs != (job == "record"):
            problems += fail(f"a {job} upload no longer keeps three days")
    return problems


def _job(text, name):
    """A job's block from a workflow, up to the next job."""
    block = text[text.index(f"\n  {name}:\n") + 1:]
    following = re.search(r"\n  [\w-]+:\n", block)
    return block[:following.start() + 1] if following else block


def case_each_project_s_slices_follow_its_own_record_and_the_merge_follows_them_all():
    """A project's slices wait for its own record job only; the merge runs after a failed project,
    and neither the projects nor the merge run on a plan with none (a replay or a control)."""
    problems = 0
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        sweep = handle.read()
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        project = handle.read()
    call, merge = _job(sweep, "project"), _job(sweep, "merge")
    if "uses: ./.github/workflows/sweep-project.yml" not in call \
            or "fail-fast: ${{ needs.plan.outputs.tier == 'reduced' }}" not in call:
        problems += fail("sweep.yml does not call sweep-project.yml once per project, each on its own "
                         "but on the reduced arm, which a failed member makes unpublishable")
    if "needs.plan.outputs.projects != '[]'" not in call:
        problems += fail("the project calls run on a plan with no project")
    if "needs: [plan, publish, project]" not in merge or "!cancelled()" not in merge \
            or "needs.plan.result == 'success'" not in merge \
            or "needs.publish.result == 'success'" not in merge \
            or "needs.plan.outputs.projects != '[]'" not in merge:
        problems += fail("the merge does not follow every project, failed ones included, and only "
                         "a plan that has projects and a published plugin")
    if re.findall(r"^  ([\w-]+):$", project.split("\njobs:\n", 1)[1], re.M) != ["record", "shard", "replay"]:
        problems += fail("sweep-project.yml is not one record job, its slices and its replay")
    if "    needs: record\n" not in _job(project, "shard"):
        problems += fail("a project's slices do not follow its own record job")
    return problems


def _release_stub(root):
    """Python source for a `gh` stub's release calls in sweep.yml's merge step: `release create`
    adds a draft to `root/releases.json` and prints its URL, the listing runs its --jq through the
    real jq over that file, a release read by id answers whether it is a draft, an asset POSTed to an upload URL is recorded in `root/uploads` (or
    refused, with `STUB_UPLOAD_FAILS` set), and a DELETE removes the release of that id."""
    return (f"import json, subprocess, sys\nargs = sys.argv[1:]\n"
            f"releases = {root!r} + '/releases.json'\n"
            f"if args[:2] == ['release', 'create']:\n"
            f"    listed = json.load(open(releases))\n"
            f"    new = 900 + len(listed)\n"
            f"    url = f'https://github.com/o/r/releases/tag/untagged-{{new}}'\n"
            f"    listed.append({{'id': new, 'tag_name': args[2], 'draft': True, 'created_at': '2026-11-01T00:00:00Z',\n"
            f"                   'html_url': url, 'assets': [],\n"
            f"                   'upload_url': f'https://uploads.github.com/repos/o/r/releases/{{new}}/assets{{{{?name,label}}}}'}})\n"
            f"    json.dump(listed, open(releases, 'w'))\n"
            f"    print(url)\n"
            f"elif '--paginate' in args:\n"
            f"    subprocess.run(['jq', '-r', args[args.index('--jq') + 1], releases], check=True)\n"
            f"elif args[0] == 'api' and args[1].startswith('repos/') and '--jq' in args:\n"
            f"    one = int(args[1].rsplit('/', 1)[1])\n"
            f"    print(next(str(r['draft']).lower() for r in json.load(open(releases)) if r.get('id') == one))\n"
            f"elif args[:3] == ['api', '-X', 'POST']:\n"
            f"    import os\n"
            f"    if os.environ.get('STUB_UPLOAD_FAILS'): sys.exit(1)\n"
            f"    open({root!r} + '/uploads', 'a').write(args[3] + ' ' + args[args.index('--input') + 1] + '\\n')\n"
            f"elif args[:3] == ['api', '-X', 'DELETE']:\n"
            f"    gone = int(args[3].rsplit('/', 1)[1])\n"
            f"    json.dump([r for r in json.load(open(releases)) if r.get('id') != gone], open(releases, 'w'))\n")


def _sweep_merge(root, plan, arm="full", split_bytes=None, isolated="off", not_measured=(),
                 releases=(), upload_fails=False, first_builds=None, ordered="off"):
    """sweep.yml's merge step over `root/downloaded`, `merge.py` stubbed to record its arguments,
    to refuse a reduced arm short of a member, as the real one does, and to report `not_measured`
    and `first_builds`;
    `split_bytes` replaces the evidence parts' size, and `releases` is what the releases API lists
    before this attempt's draft."""
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        merge = _sweep_step(handle.read(), "\n      - name: merge, and attach to a draft release")
    if split_bytes:
        merge = re.sub(r"(\| split -b )\d+", rf"\g<1>{split_bytes}", merge)
    bin_dir, bench = os.path.join(root, "bin"), os.path.join(root, "bench")
    os.makedirs(bin_dir, exist_ok=True)
    os.makedirs(bench, exist_ok=True)
    shutil.copy(os.path.join(os.path.dirname(WORKFLOWS), "..", "bench", "sweep_parts.py"), bench)
    shutil.copy(os.path.join(os.path.dirname(WORKFLOWS), "..", "bench", "progress.py"), bench)
    with open(os.path.join(root, "releases.json"), "w", encoding="utf-8") as handle:
        json.dump(list(releases), handle)
    with open(os.path.join(bin_dir, "gh"), "w", encoding="utf-8") as handle:
        handle.write(f"#!{sys.executable}\n{_release_stub(root)}"
                     f"open({root!r} + '/gh-args', 'a').write(''.join(a + '\\n' for a in args))\n"
                     f"open({root!r} + '/gh-calls', 'a').write(' '.join(args) + '\\n')\n")
    os.chmod(os.path.join(bin_dir, "gh"), 0o755)
    with open(os.path.join(bench, "merge.py"), "w", encoding="utf-8") as handle:
        handle.write(f"import json, os, sys\njson.dump(sys.argv[1:], open({root!r} + '/merge-args', 'w'))\n"
                     "if 'reduced' in sys.argv and '--missing' in sys.argv: sys.exit(1)\n"
                     "os.makedirs('merged', exist_ok=True)\n"
                     f"json.dump({{'missing': {{}}, 'not_measured': {list(not_measured)!r}, "
                     f"'first_builds': {first_builds or {}!r}}}, "
                     "open('merged/sweep.json', 'w'))\n")
    env = {**os.environ, "PATH": bin_dir + os.pathsep + os.environ.get("PATH", ""),
           "PLAN": json.dumps([{"project": n} for n in plan]), "ARM": arm, "RUN": "7",
           "ISOLATED": isolated, "ORDERED": ordered, "REPO": "o/r", **({"STUB_UPLOAD_FAILS": "1"} if upload_fails else {})}
    return subprocess.run(["bash", "-c", merge], cwd=root, env=env, capture_output=True, text=True)


def _recorded(root, name, slices, shards):
    """A project's record artifact cut into `slices` slices, and the shard artifacts `shards`."""
    record = os.path.join(root, "downloaded", f"record-{name}", name)
    state = os.path.join(root, "state", name)
    os.makedirs(record)
    os.makedirs(os.path.join(state, "results"))
    os.makedirs(os.path.join(state, "logs", "evidence"))
    with open(os.path.join(record, "accepted.json"), "w", encoding="utf-8") as handle:
        json.dump({"slices": [[]] * slices}, handle)
    with open(os.path.join(state, "results", f"{name}.json"), "w", encoding="utf-8") as handle:
        handle.write("{}")
    subprocess.run(["tar", "-czf", os.path.join(record, "state.tar.gz"), "-C", state,
                    "results", "logs"], check=True)
    for k in shards:
        shard = os.path.join(root, "downloaded", f"shard-{name}-{k}-of-{slices}")
        os.makedirs(os.path.join(shard, name))
        os.makedirs(os.path.join(shard, "evidence"))
        with open(os.path.join(shard, name, f"shard-{k}-of-{slices}.json"), "w", encoding="utf-8") as handle:
            handle.write("{}")
        open(os.path.join(shard, "evidence", "e.tar.gz"), "w").close()


def case_a_failed_project_is_declared_missing_and_the_rest_still_merge():
    """One failed project must not cost the others their rows, and a sweep short of one must say so
    and fail: kafka's record failed, kafka-core lost a shard and detekt was cut into no slices, so
    only okio is merged, the release notes name the other three, and the run ends red. The merge
    reads which from the artifacts alone."""
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        _recorded(root, "okio", 2, (1, 2))
        _recorded(root, "kafka-core", 2, (1,))
        _recorded(root, "detekt", 0, ())
        # Another project's artifact whose name begins this one's: not kafka's record.
        _recorded(root, "kafka-extra", 1, (1,))
        done = _sweep_merge(root, ("kafka", "kafka-core", "okio", "detekt"))
        merged = json.load(open(os.path.join(root, "merge-args")))
        notes = open(os.path.join(root, "gh-args")).read()
        if done.returncode == 0:
            problems += fail("a sweep short of three projects ended green")
        if "PARTIAL" not in notes:
            problems += fail("a partial sweep's draft release is titled as a complete one")
        if sorted(os.listdir(os.path.join(root, "art"))) != ["okio"]:
            problems += fail(f"merged {os.listdir(os.path.join(root, 'art'))}, not okio alone")
        for name in ("kafka=its record job failed", "kafka-core=shard(s) 2 of 2 failed",
                     "detekt=it was cut into no slices"):
            if name not in merged or name not in notes:
                problems += fail(f"{name!r} is not declared to the merge and in the notes: {merged}")
    with tempfile.TemporaryDirectory() as root:
        _recorded(root, "okio", 1, (1,))
        done = _sweep_merge(root, ("okio", "kafka"), arm="reduced")
        if done.returncode == 0 or os.path.exists(os.path.join(root, "gh-args")):
            problems += fail("a reduced arm short of a member was published")
    return problems


def case_a_link_planted_in_an_artifact_never_reaches_what_the_merge_publishes():
    """The jobs that ran a guest's build hand the merge their files, and the merge publishes what it
    copies: a link among them, plain or in an archive, once copied the file it named, the checkout's
    credentials or the job's environment. Its project is declared missing, or its file left out, and
    the others still merge."""
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        secret = os.path.join(root, "secret")
        with open(secret, "w", encoding="utf-8") as handle:
            handle.write("TOKEN-OF-THE-RUNNER")
        for name in ("okio", "state", "listed", "sliced", "proof", "packed", "broken", "garbled", "halved"):
            _recorded(root, name, 1, (1,))
        down = os.path.join(root, "downloaded")

        def plant(path):
            os.makedirs(os.path.dirname(path), exist_ok=True)
            if os.path.lexists(path):
                os.remove(path)
            os.symlink(secret, path)

        def repack(archive, entry, target):
            """The archive again with one entry a link."""
            with tempfile.TemporaryDirectory() as tree:
                subprocess.run(["tar", "-xzf", archive, "-C", tree], check=True)
                plant(os.path.join(tree, entry))
                subprocess.run(["tar", "-czf", target, "-C", tree, *sorted(os.listdir(tree))], check=True)

        state = os.path.join(down, "record-state", "state", "state.tar.gz")
        repack(state, "results/state.json", state)
        plant(os.path.join(down, "record-listed", "listed", "accepted.json"))
        plant(os.path.join(down, "record-packed", "packed", "state.tar.gz"))
        with open(os.path.join(down, "record-broken", "broken", "state.tar.gz"), "wb") as handle:
            handle.write(b"no archive")
        for garbled in (("record-garbled", "garbled", "accepted.json"),
                        ("shard-halved-1-of-1", "halved", "shard-1-of-1.json")):
            with open(os.path.join(down, *garbled), "w", encoding="utf-8") as handle:
                handle.write('{"slices": [')
        plant(os.path.join(down, "shard-sliced-1-of-1", "sliced", "shard-1-of-1.json"))
        plant(os.path.join(down, "shard-proof-1-of-1", "evidence", "e.tar.gz"))
        # Files the merge copies where they are there: how an arm ended, the doctor's, a second pass's.
        plant(os.path.join(down, "arms-okio", "okio", "shared.json"))
        plant(os.path.join(down, "doctor-okio", "okio", "doctor.json"))
        plant(os.path.join(down, "isolated-okio", "okio", "recording.json"))
        plant(os.path.join(down, "isolated-shard-okio-1-of-1", "shard-1-of-1.json"))
        # A folder reached through a link holds files that are none.
        os.symlink(root, os.path.join(down, "budget-okio"))
        # The shared recording's evidence, which the two replays read once unpacked.
        shared = os.path.join(root, "state", "okio", "logs", "evidence", "okio-shared.tar.gz")
        with tempfile.TemporaryDirectory() as tree:
            # In a folder left closed to writing, where a link cannot simply be removed.
            plant(os.path.join(tree, "okio", "closed", "decisions.tsv"))
            os.chmod(os.path.join(tree, "okio", "closed"), 0o555)
            subprocess.run(["tar", "-czf", shared, "-C", tree, "okio"], check=True)
            os.chmod(os.path.join(tree, "okio", "closed"), 0o755)
        # A pipe where an archive is copied from, and another project's name on one.
        os.mkfifo(os.path.join(os.path.dirname(shared), "okio-budget.tar.gz"))
        shutil.copy(shared, os.path.join(os.path.dirname(shared), "proof-shared.tar.gz"))
        subprocess.run(["tar", "-czf", os.path.join(down, "record-okio", "okio", "state.tar.gz"), "-C",
                        os.path.join(root, "state", "okio"), "results", "logs"], check=True)
        # Stands in for the replays: what they would read of the unpacked evidence.
        os.makedirs(os.path.join(root, "bench"), exist_ok=True)
        with open(os.path.join(root, "bench", "link_replay.py"), "w", encoding="utf-8") as handle:
            handle.write(f"import os\nopen({root!r} + '/replayed', 'w').write(' '.join(sorted("
                         "n for _, _, names in os.walk('optimistic-archive') for n in names)))\n")
        done = _sweep_merge(root, ("packed", "broken", "garbled", "halved", "okio", "state", "listed", "sliced", "proof"))
        art = {os.path.relpath(os.path.join(at, name), root) for top in ("art", "evidence")
               for at, _, names in os.walk(os.path.join(root, top)) for name in names}
        leaked = []
        for top in ("art", "evidence", "merged", "unpacked", "optimistic-archive"):
            for at, _, names in os.walk(os.path.join(root, top)):
                for name in names:
                    path = os.path.join(at, name)
                    with open(path, "rb") as handle:
                        if os.path.islink(path) or b"TOKEN" in handle.read():
                            leaked.append(os.path.relpath(path, root))
        if leaked:
            problems += fail(f"a planted link's file reached {leaked}")
        asked = json.load(open(os.path.join(root, "merge-args"))) if os.path.exists(os.path.join(root, "merge-args")) else []
        for declared in ("state=its record holds no results file", "listed=its record job failed",
                         "sliced=shard(s) 1 of 1 failed", "packed=its record's state did not unpack",
                         "broken=its record's state did not unpack",
                         "garbled=its accepted list cannot be read", "halved=shard(s) 1 of 1 failed"):
            if declared not in asked:
                problems += fail(f"{declared!r} is not declared to the merge: {asked}, {done.stderr[-500:]}")
        if "evidence/proof-shared.tar.gz" in art:
            problems += fail("one project's evidence took another's name")
        for kept in ("evidence/okio-shared.tar.gz", "art/okio/recording.json", "art/okio/shard-1-of-1.json", "art/proof/recording.json",
                     "evidence/shard-okio-1-of-1-e.tar.gz"):
            if kept not in art:
                problems += fail(f"a link beside it cost the merge {kept}: {sorted(art)}")
        if sorted(name for name in os.listdir(os.path.join(root, "art"))) != ["okio", "proof"]:
            problems += fail(f"merged {os.listdir(os.path.join(root, 'art'))}")
        replayed = os.path.join(root, "replayed")
        if not os.path.exists(replayed) or "decisions.tsv" in open(replayed).read():
            problems += fail("the replays were given a planted link, or did not run")
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        text = handle.read()
    # An earlier run's files too, once both of its downloads are unpacked and before any is read.
    merge = _sweep_step(text, "\n      - name: merge, and attach to a draft release")
    if not merge.index("-C previous\n") < merge.index("only_files previous\n") < merge.index("completes=(--completes previous)"):
        problems += fail("the merge reads an earlier run's files with their links in place")
    # No job that can write keeps the checkout's credentials beside a guest's files.
    for name in ("merge", "narrow-merge"):
        job = _job_block(text, name)
        checkout = job[job.index("actions/checkout@"):]
        if "contents: write" not in job or "persist-credentials: false" not in checkout[:checkout.index("\n      - ")]:
            problems += fail(f"sweep.yml's {name} job leaves its credentials in the checkout")
    script = _sweep_step(text, "\n      - name: sum, and attach to a draft release")
    with tempfile.TemporaryDirectory() as root:
        folder = os.path.join(root, "downloaded", "narrow-okio", "results", "forcing-v1-narrow-line-only")
        os.makedirs(folder)
        open(os.path.join(folder, "mockito.json"), "w").close()
        os.symlink(__file__, os.path.join(folder, "okio.json"))
        _run_step(script[:script.index("mapfile -t planned")], cwd=root)
        copied = os.listdir(os.path.join(root, "bench", "results", "forcing-v1-narrow-line-only"))
        if copied != ["mockito.json"]:
            problems += fail(f"the line-only merge copied {copied}")
    return problems


def case_an_arm_that_measured_nothing_makes_the_sweep_partial_and_red_after_its_release():
    """Each project's outcome files reach merge.py, a declared project's too and never another
    project's, and a sweep that names an arm not measured other than by design is titled PARTIAL
    and ends red once its release is up; a skip by design alone changes neither."""
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        _recorded(root, "okio", 1, (1,))
        for artifact, project, file in (("arms-okio", "okio", "budget.json"),
                                        ("arms-okio-1-of-1", "okio", "isolated-1-of-1.json"),
                                        ("arms-okio-replay", "okio", "replay.json"),
                                        ("arms-kafka", "kafka", "shared.json"),
                                        ("arms-okio-extra", "okio-extra", "shared.json")):
            os.makedirs(os.path.join(root, "downloaded", artifact, project))
            open(os.path.join(root, "downloaded", artifact, project, file), "w").close()
        _sweep_merge(root, ("okio", "kafka"))
        handed = {name: sorted(os.listdir(os.path.join(root, "art", name, "arms")))
                  for name in ("okio", "kafka")}
        asked = json.load(open(os.path.join(root, "merge-args")))
    if handed != {"okio": ["budget.json", "isolated-1-of-1.json", "replay.json"],
                  "kafka": ["shared.json"]}:
        problems += fail(f"the merge was handed the outcomes {handed}")
    if asked[asked.index("--commit-replay") + 1:][:1] != ["commit-replay.json"]:
        problems += fail(f"merge.py was not handed the real-commit figure: {asked}")
    unmeasured = {"project": "okio", "arm": "budget", "slice": None, "status": "not-measured",
                  "cause": "recording-failed", "cause_detail": "exit 1"}
    by_design = {**unmeasured, "project": "demo-maven", "status": "by-design", "cause": "maven"}
    for entries, red in (([unmeasured, by_design], True), ([by_design], False)):
        with tempfile.TemporaryDirectory() as root:
            _recorded(root, "okio", 1, (1,))
            done = _sweep_merge(root, ("okio",), not_measured=entries)
            notes = open(os.path.join(root, "gh-args")).read()
            calls = open(os.path.join(root, "gh-calls")).read().splitlines()
        if (done.returncode != 0) is not red or ("PARTIAL" in notes) is not red \
                or ("okio budget (recording-failed)" in notes) is not red:
            problems += fail(f"{[e['status'] for e in entries]}: exit {done.returncode}, {notes!r}")
        if [c.split()[-1] for c in calls[-1:]] != ["sweep-7.tar.gz"]:
            problems += fail(f"{[e['status'] for e in entries]}: the release was not up first: {calls}")
    # A gap the project's file says to expect is a warning beside whatever else is red.
    expected = {**unmeasured, "project": "iceberg", "status": "expected", "cause": "too-few-minutes",
                "expected_because": "its recording is too long"}
    for entries, red in (([expected, by_design], False), ([expected, unmeasured], True)):
        with tempfile.TemporaryDirectory() as root:
            _recorded(root, "okio", 1, (1,))
            done = _sweep_merge(root, ("okio",), not_measured=entries)
            notes = open(os.path.join(root, "gh-args")).read()
        warned = "::warning::expected: iceberg budget not measured (too-few-minutes): its recording is too long"
        if (done.returncode != 0) is not red or ("PARTIAL" in notes) is not red or warned not in done.stdout \
                or "iceberg" in "".join(line for line in done.stdout.splitlines() if "::error::" in line):
            problems += fail(f"{[e['status'] for e in entries]}: exit {done.returncode}, {done.stdout}")
    return problems


def case_a_clean_build_only_yoriwake_breaks_turns_the_sweep_red_and_a_broken_project_does_not():
    """The project whose clean first build fails only with yoriwake keeps its rows, is named, and
    ends the run red once the release is up. One that fails without yoriwake too is missing from
    the sweep, so its release is PARTIAL, and the run stays green."""
    problems = 0
    build = {"status": "fails-only-with-yoriwake", "phase": "before-tests", "cause": "no jar"}
    for status, red in (("fails-only-with-yoriwake", True), ("fails-without-yoriwake", False),
                        ("passed-again", False), ("undecided", False), ("ok", False)):
        with tempfile.TemporaryDirectory() as root:
            _recorded(root, "okio", 1, (1,))
            done = _sweep_merge(root, ("okio",), first_builds={"okio": {**build, "status": status}})
            notes = open(os.path.join(root, "gh-args")).read()
            calls = open(os.path.join(root, "gh-calls")).read().splitlines()
        if (done.returncode != 0) is not red or ("Clean build fails only with yoriwake: okio (before-tests: no jar)" in notes) is not red \
                or ("::error::clean build fails only with yoriwake: okio" in done.stdout) is not red:
            problems += fail(f"a first build {status}: exit {done.returncode}, {notes!r}")
        if [c.split()[-1] for c in calls[-1:]] != ["sweep-7.tar.gz"] or "PARTIAL" in notes:
            problems += fail(f"a first build {status}: the release is not whole: {calls}, {notes!r}")
    with tempfile.TemporaryDirectory() as root:
        _recorded(root, "okio", 1, (1,))
        done = _sweep_merge(root, ("okio",), first_builds={"okio": {
            **build, "status": "known-failures-with-yoriwake", "known_because": {"p.A": "why a", "p.B": "why b"}}})
        for cls in "AB":
            if f"::warning::expected: okio clean build, p.{cls} fails only with yoriwake: why {cls.lower()}" \
                    not in done.stdout:
                problems += fail(f"a clean build's known failure p.{cls} is not warned about: {done.stdout}")
        if done.returncode or "::error::" in done.stdout:
            problems += fail(f"a clean build's known failures: exit {done.returncode}, {done.stdout}")
    broken = {"status": "project-broken", "cause": "fails-without-yoriwake", "cause_detail": "no task"}
    entry = {**broken, "project": "kafka", "arm": "shared", "slice": None}
    with tempfile.TemporaryDirectory() as root:
        _recorded(root, "okio", 1, (1,))
        arms = os.path.join(root, "downloaded", "arms-kafka", "kafka")
        os.makedirs(arms)
        with open(os.path.join(arms, "shared.json"), "w", encoding="utf-8") as handle:
            json.dump(broken, handle)
        done = _sweep_merge(root, ("okio", "kafka"), not_measured=[entry])
        notes = open(os.path.join(root, "gh-args")).read()
        asked = json.load(open(os.path.join(root, "merge-args")))
    declared = "kafka=it fails its own build without yoriwake too"
    if done.returncode != 0 or "::error::" in done.stdout:
        problems += fail(f"a project broken without yoriwake too: exit {done.returncode}, {done.stdout}")
    if declared not in asked or declared not in notes or "PARTIAL" not in notes:
        problems += fail(f"a broken project is not declared: {asked}, {notes!r}")
    return problems


def case_a_record_job_ends_green_only_for_a_project_broken_without_yoriwake_too():
    """run.py's exit 5 measures nothing and is no failure of the job; any other is one."""
    problems = 0
    for code in (5, 1, 3):
        with tempfile.TemporaryDirectory() as root:
            done, asked, outputs, _ = _record_step(root, False, exits=code)
        green = code == 5
        if (done.returncode == 0) is not green or asked is not None:
            problems += fail(f"run.py exiting {code}: the step exited {done.returncode}, cut {asked}")
        if outputs != ({"broken": "true", "shards": "[]", "of": "0"} if green else {}):
            problems += fail(f"run.py exiting {code}: the job's outputs are {outputs}")
    return problems


def case_the_doctor_is_asked_after_the_record_s_upload_and_never_decides_the_sweep():
    """The doctor runs on the shared map, so before the budget recording replaces it, and after the
    record's upload, so nothing it writes reaches a slice; neither its step nor its comparison can
    fail a job, and what it printed is in the release beside its project's rows."""
    problems = 0
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        record = _job(handle.read(), "record")
    steps = _steps(record)

    def place(marker):
        found = [i for i, step in enumerate(steps) if marker in step]
        return found[0] if len(found) == 1 else fail(f"{len(found)} record steps hold {marker!r}") - 2

    asked, kept = place("bench/doctor_check.py"), place("name: doctor-${{ fromJSON(inputs.project).project }}")
    order = [place("name: record-${{ fromJSON(inputs.project).project }}"), asked, kept,
             place("name: pack the dependencies"), place("name: record the budget map")]
    if -1 in order or order != sorted(order):
        problems += fail(f"the doctor's place among the record job's steps is {order}")
    for i in (asked, kept):
        if "continue-on-error: true" not in steps[i] or "!inputs.replay_only" not in steps[i]:
            problems += fail(f"a doctor step can fail the record job, or runs with no row: {steps[i]}")
    for i, wanted in ((asked, ("timeout-minutes: 10", "unset GITHUB_STEP_SUMMARY",
                               """bench/doctor_check.py "$(jq -r '.[0]' <<< "$ARGS")" """,
                               '--results "bench/results/$NAME.json"', '--out "$RUNNER_TEMP/doctor/$NAME"')),
                      (kept, ("overwrite: true", "if-no-files-found: ignore", "path: ${{ runner.temp }}/doctor/"))):
        for needed in wanted:
            if needed not in steps[i]:
                problems += fail(f"a doctor step lacks {needed!r}")
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        merge = _job_block(handle.read(), "merge")
    if "|doctor)-*'" not in merge or "--doctor-check doctor-check.json" not in merge:
        problems += fail("the merge does not download the doctor's files, or its page leaves them out")
    # `doctor_check.py` is absent beside the stubbed merge, as a fault in it: warned, not failed.
    for present in (False, True):
        with tempfile.TemporaryDirectory() as root:
            _recorded(root, "okio", 1, (1,))
            for artifact, project in (("doctor-okio", "okio"), ("doctor-okio-extra", "okio-extra")):
                os.makedirs(os.path.join(root, "downloaded", artifact, project))
                open(os.path.join(root, "downloaded", artifact, project, "check.json"), "w").close()
            if present:
                os.makedirs(os.path.join(root, "bench"))
                for name in ("doctor_check.py", "sweep_data.py", "process.py"):
                    shutil.copy(os.path.join(os.path.dirname(WORKFLOWS), "..", "bench", name),
                                os.path.join(root, "bench"))
            done = _sweep_merge(root, ("okio",))
            held = subprocess.run(["tar", "-tzf", os.path.join(root, "sweep-7.tar.gz")],
                                  capture_output=True, text=True).stdout.splitlines()
        if done.returncode != 0:
            problems += fail(f"the doctor's comparison decided the sweep: {done.stdout[-500:]}{done.stderr[-500:]}")
        if "art/okio/doctor/check.json" not in held or ("doctor-check.json" in held) is not present:
            problems += fail(f"the release holds {held}")
        if ("were not compared" in done.stdout) is present:
            problems += fail("a failed comparison is not warned about, or one that ran is")
    # A completed run's projects are compared from the files beside their rows, and the comparison
    # comes after those joined this run's.
    joined, compared = merge.find("for kept in previous/art/*/; do"), merge.find("doctor_check.py --merge art")
    if not 0 < joined < compared < merge.find('tar -czf "sweep-$RUN.tar.gz"'):
        problems += fail("a completed run's projects are not among those compared")
    script = re.search(r"          doctored=\(.*?\n          python3 bench/doctor_check.py [^\n]*\n", merge, re.S)
    with tempfile.TemporaryDirectory() as root:
        os.makedirs(os.path.join(root, "art", "earlier"))
        done = subprocess.run(["bash", "-c", "set -eu; planned=(okio); python3() { echo \"$@\"; }\n"
                               + (script.group(0) if script else "") + "true\n"],
                              cwd=root, capture_output=True, text=True)
    if "--planned okio earlier --out" not in done.stdout:
        problems += fail(f"the comparison names {done.stdout!r}{done.stderr!r}")
    return problems


def case_each_release_asset_of_a_sweep_stays_under_github_s_limit():
    """GitHub refuses a release asset of 2 GiB or more, and the 0.5.0 sweep's single tarball
    outgrew it: the evidence goes up in parts under the limit, which put together in name order
    are one tar holding all of it, and the tarball holds the merged results alone."""
    problems = 0
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        merge = _sweep_step(handle.read(), "\n      - name: merge, and attach to a draft release")
    size = re.search(r"\| split -b (\d+) ", merge)
    if not size or not 0 < int(size.group(1)) < 2 ** 31:
        problems += fail(f"the evidence is not split into parts under 2 GiB: {size and size.group(0)}")
    with tempfile.TemporaryDirectory() as root:
        _recorded(root, "okio", 2, (1, 2))
        for k in (1, 2):
            with open(os.path.join(root, "downloaded", f"shard-okio-{k}-of-2", "evidence", "e.tar.gz"),
                      "w") as handle:
                handle.write("evidence " * 1000)
        # Parts small enough that this evidence takes several.
        done = _sweep_merge(root, ("okio",), split_bytes=4000)
        if done.returncode:
            return problems + fail(f"the merge failed: {done.stdout} {done.stderr}")
        listed, parts, evidence = _published(root, 7)
        uploaded = open(os.path.join(root, "gh-args")).read().split("\n")
        if len(parts) < 2 or any(name not in uploaded for name in ["sweep-7.tar.gz", *parts]):
            problems += fail(f"the release does not carry the tarball and every part: {parts} {uploaded}")
        calls = open(os.path.join(root, "gh-calls")).read().splitlines()
        if not calls[-1].startswith("api -X POST") or calls[-1].split()[-1] != "sweep-7.tar.gz":
            problems += fail(f"the tarball, which marks a complete upload, is not uploaded last: {calls}")
        if any(path.startswith("evidence/") for path in listed):
            problems += fail("the tarball still holds the evidence")
        tree = os.path.join(root, "unpacked-tarball")
        os.makedirs(tree)
        subprocess.run(["tar", "-xzf", os.path.join(root, "sweep-7.tar.gz"), "-C", tree], check=True)
        listing = [line.split("\t")[0] for line in
                   open(os.path.join(tree, "evidence-parts.tsv")).read().splitlines()] \
            if os.path.exists(os.path.join(tree, "evidence-parts.tsv")) else None
        if listing != parts:
            problems += fail(f"the tarball's manifest lists {listing}, not the parts {parts}")
        if sorted(evidence) != ["evidence/", "evidence/shard-okio-1-of-2-e.tar.gz",
                                "evidence/shard-okio-2-of-2-e.tar.gz"]:
            problems += fail(f"the parts put together hold {evidence}")
    return problems


def case_a_re_run_merge_uploads_its_tarball_to_the_draft_it_created():
    """Each merge attempt of a run creates its own draft under one tag, so a re-run's tarball goes
    to the draft that attempt created: by the tag it went to the earlier attempt's, which already
    held one, and the upload failed (0.7.0's sweep)."""
    earlier = {"id": 1, "tag_name": "sweep-7", "draft": True, "created_at": "2026-10-01T00:00:00Z",
               "html_url": "https://github.com/o/r/releases/tag/untagged-1",
               "upload_url": "https://uploads.github.com/repos/o/r/releases/1/assets{?name,label}",
               "assets": [{"name": "sweep-7.tar.gz", "id": 11}]}
    with tempfile.TemporaryDirectory() as root:
        _recorded(root, "okio", 1, (1,))
        done = _sweep_merge(root, ("okio",), releases=[earlier])
        uploads = open(os.path.join(root, "uploads")).read().splitlines() \
            if os.path.exists(os.path.join(root, "uploads")) else []
        calls = open(os.path.join(root, "gh-calls")).read().splitlines()
    expected = ["https://uploads.github.com/repos/o/r/releases/901/assets?name=sweep-7.tar.gz "
                "sweep-7.tar.gz"]
    if done.returncode or uploads != expected or any("release upload" in c for c in calls):
        return fail(f"a re-run's tarball: exit {done.returncode}, uploaded {uploads}, calls {calls}")
    # A created draft the listing does not name exactly once (here twice) gets no tarball.
    with tempfile.TemporaryDirectory() as root:
        _recorded(root, "okio", 1, (1,))
        done = _sweep_merge(root, ("okio",), releases=[
            {**earlier, "html_url": "https://github.com/o/r/releases/tag/untagged-901"}])
        if done.returncode == 0 or "not listed once" not in done.stdout \
                or os.path.exists(os.path.join(root, "uploads")):
            return fail(f"a draft listed twice: exit {done.returncode}, {done.stdout[-300:]!r}")
    return 0


def case_a_re_run_merge_leaves_one_draft_for_its_tag_once_its_tarball_is_up():
    """Every reader that names a sweep's release by its tag (a download, the maintainer publishing
    it) must find the draft holding every part and the tarball: once this attempt's tarball is up,
    the earlier attempts' drafts of the run go, a partial one too, never a published release nor
    another run's. An attempt whose upload fails deletes nothing, so the last good draft stays, nor
    does one that lacks a project an earlier attempt may hold."""
    problems = 0
    def release(number, tag, draft=True, assets=("sweep-7.tar.gz",)):
        return {"id": number, "tag_name": tag, "draft": draft, "created_at": "2026-10-01T00:00:00Z",
                "html_url": f"https://github.com/o/r/releases/tag/untagged-{number}",
                "upload_url": f"https://uploads.github.com/repos/o/r/releases/{number}/assets{{?name,label}}",
                "assets": [{"name": name, "id": number * 10} for name in assets]}
    earlier = [release(1, "sweep-7"), release(2, "sweep-7", assets=()), release(3, "sweep-7", draft=False),
               release(4, "sweep-8")]
    for fails in (False, True):
        with tempfile.TemporaryDirectory() as root:
            _recorded(root, "okio", 1, (1,))
            done = _sweep_merge(root, ("okio",), releases=earlier, upload_fails=fails)
            left = sorted(r["id"] for r in json.load(open(os.path.join(root, "releases.json"))))
            calls = open(os.path.join(root, "gh-calls")).read().splitlines()
        deletes = [i for i, call in enumerate(calls) if call.startswith("api -X DELETE")]
        upload = next((i for i, call in enumerate(calls) if call.startswith("api -X POST")), None)
        if fails:
            if done.returncode == 0 or deletes or left != [1, 2, 3, 4, 904]:
                problems += fail(f"a failed upload: exit {done.returncode}, deleted at {deletes}, left {left}")
        elif done.returncode or left != [3, 4, 904] or not deletes or min(deletes) < upload:
            problems += fail(f"a re-run: exit {done.returncode}, left {left}, calls {calls}")
    with tempfile.TemporaryDirectory() as root:
        _recorded(root, "okio", 1, (1,))
        done = _sweep_merge(root, ("okio", "kafka"), releases=earlier)
        left = sorted(r["id"] for r in json.load(open(os.path.join(root, "releases.json"))))
    if left != [1, 2, 3, 4, 904] or "earlier drafts of sweep-7 are kept" not in done.stdout:
        problems += fail(f"an attempt lacking a project deleted earlier drafts: left {left}")
    return problems


def case_the_merge_runs_both_replays_over_the_shared_recordings_whatever_they_find():
    """The shared recordings' decision records are whole on the merge's disk alone, so the
    optimistic and the link replay run there, over this run's and a completed run's evidence, and
    their reports ride in the tarball; a report naming problems, or none at all, leaves the sweep
    as it was."""
    return sum(_merge_runs_the_replay(f"{name}_replay.py", f"{name}-replay.json")
               for name in ("optimistic", "link"))


def case_the_release_says_when_the_optimistic_replay_could_not_decide_rows():
    """Its report's figures read the same over every row and over a few, and nothing opens it by
    itself, so the release and the run page say what is not in them."""
    problems = 0
    for report, said in (({"eligible": 4, "undecided": 0, "rows": [{}] * 4}, None),
                         ({"eligible": 4, "undecided": 1, "rows": [{}] * 3},
                          "1 of 4 rows could not be decided"),
                         ({"eligible": 4, "undecided": 4, "rows": []}, "none of 4 rows could be decided"),
                         ("not json", "its report cannot be read"), (None, "no report was written")):
        with tempfile.TemporaryDirectory() as root:
            _recorded(root, "okio", 1, (1,))
            os.makedirs(os.path.join(root, "bench"), exist_ok=True)
            text = report if isinstance(report, str) else json.dumps(report)
            with open(os.path.join(root, "bench", "optimistic_replay.py"), "w") as handle:
                handle.write("import sys\n" + (f"open('optimistic-replay.json', 'w').write({text!r})\n"
                                               if report is not None else "") + "sys.exit(1)\n")
            done = _sweep_merge(root, ("okio",))
            notes = open(os.path.join(root, "gh-args")).read()
        for place, words in (("the release", notes), ("the run page", done.stdout)):
            if (said is None and "Optimistic replay:" in words) or (said is not None and said not in words):
                problems += fail(f"{report}: {place} does not say {said!r}: {words[-300:]}")
        if done.returncode:
            problems += fail(f"{report} ended the merge red: {done.stdout[-300:]}")
    return problems


def _merge_runs_the_replay(script, report):
    problems = 0
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        merge = _sweep_step(handle.read(), "\n      - name: merge, and attach to a draft release")
    marks = [merge.find(mark) for mark in ("declared=()", 'cp "previous/evidence/$kept"',
                                           f"bench/{script}", "tar -cf - evidence")]
    if min(marks) < 0 or marks != sorted(marks):
        problems += fail(f"{script} does not run after the completion's evidence "
                         "joins and before the evidence is split, nor apart from replay_only")
    for exits, writes in ((0, True), (1, True), (2, False)):
        with tempfile.TemporaryDirectory() as root:
            _recorded(root, "okio", 1, (1,))
            # As a recording archives its evidence: the project's logs folder at the top.
            shared = os.path.join(root, "shared")
            os.makedirs(os.path.join(shared, "okio"))
            open(os.path.join(shared, "okio", "decisions.parts"), "w").close()
            evidence = os.path.join(root, "downloaded", "shard-okio-1-of-1", "evidence")
            subprocess.run(["tar", "-czf", os.path.join(evidence, "okio-shared.tar.gz"),
                            "-C", shared, "okio"], check=True)
            with open(os.path.join(evidence, "kafka-shared.tar.gz"), "w") as handle:
                handle.write("not a tarball")
            os.makedirs(os.path.join(root, "bench"))
            with open(os.path.join(root, "bench", script), "w") as handle:
                handle.write("import json, os, sys\nargs = sys.argv[1:]\n"
                             "archive = args[args.index('--archive') + 1]\n"
                             "json.dump([args, sorted(os.path.join(d, f) for d, _, fs in "
                             f"os.walk(archive) for f in fs)], open({root!r} + '/replayed', 'w'))\n"
                             + ("json.dump({'problems': ['x']}, open(args[args.index('--out') + 1], 'w'))\n"
                                if writes else "") + f"sys.exit({exits})\n")
            done = _sweep_merge(root, ("okio",))
            if not os.path.exists(os.path.join(root, "replayed")):
                return problems + fail(f"the merge did not run {script}")
            args, read = json.load(open(os.path.join(root, "replayed")))
            listed, _, _ = _published(root, 7)
            left = os.path.exists(os.path.join(root, "optimistic-archive"))
        if done.returncode:
            problems += fail(f"exit {exits} of {script} ended the merge red: {done.stdout[-300:]}")
        if "::warning::evidence/shard-okio-1-of-1-kafka-shared.tar.gz did not unpack" not in done.stdout:
            problems += fail(f"a shared recording that does not unpack is not named: {done.stdout[-300:]}")
        # Only the optimistic replay asks the agent, the one the run published.
        agent = args[args.index("--agent") + 1] if "--agent" in args else None
        if agent != ("plugin-under-test" if script == "optimistic_replay.py" else None):
            problems += fail(f"{script} was handed the agent at {agent}")
        # The path a row's `replay.decisions` names, from the checkout's root.
        if args[args.index("--results") + 1] != "merged" \
                or read != ["optimistic-archive/bench/logs/okio/decisions.parts"]:
            problems += fail(f"the replay did not read merged/ over the unpacked shared records: {args} {read}")
        if (report in listed) is not writes or left:
            problems += fail(f"{report} written {writes}: the tarball holds {listed}, scratch left {left}")
    return problems


def _replay(root, split, damage=None):
    """sweep.yml's replay step over a published sweep 5 holding demo's rows and evidence, in one
    tarball or with its evidence split; what `replay_decisions.py` found in bench/."""
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        script = _sweep_step(handle.read(), "\n      - name: replay the last published sweep")
    bin_dir, assets = os.path.join(root, "bin"), os.path.join(root, "assets")
    for directory in (bin_dir, assets, os.path.join(root, "bench")):
        os.makedirs(directory)
    shutil.copy(os.path.join(os.path.dirname(WORKFLOWS), "..", "bench", "sweep_parts.py"),
                os.path.join(root, "bench"))
    _earlier_release(assets, 5, "demo", split)
    os.rename(os.path.join(assets, "asset-5.tar.gz"), os.path.join(assets, "sweep-5.tar.gz"))
    if split:
        for k, suffix in ((1, "aaa"), (2, "aab")):
            os.rename(os.path.join(assets, f"asset-{50 + k}.tar.gz"),
                      os.path.join(assets, f"sweep-5-evidence.tar.part-{suffix}"))
        last = os.path.join(assets, "sweep-5-evidence.tar.part-aab")
        if damage == "missing":
            os.remove(last)
        elif damage == "short":
            with open(last, "r+b") as handle:
                handle.truncate(100)
    shutil.rmtree(os.path.join(assets, "tree-5"))
    with open(os.path.join(bin_dir, "gh"), "w", encoding="utf-8") as handle:
        handle.write("#!/bin/sh\ncase $2 in\n  list) echo sweep-5 ;;\n"
                     f'  download) mkdir -p "$7"; for f in {assets}/*; do '
                     'case ${f##*/} in $5) cp "$f" "$7/" ;; esac; done ;;\nesac\n')
    os.chmod(os.path.join(bin_dir, "gh"), 0o755)
    with open(os.path.join(root, "gradlew"), "w", encoding="utf-8") as handle:
        handle.write("#!/bin/sh\n")
    os.chmod(os.path.join(root, "gradlew"), 0o755)
    with open(os.path.join(root, "bench", "replay_decisions.py"), "w", encoding="utf-8") as handle:
        handle.write("import os\nprint(sorted(os.path.relpath(os.path.join(d, f), 'bench') "
                     "for d, _, fs in os.walk('bench') for f in fs))\n")
    env = {**os.environ, "PATH": bin_dir + os.pathsep + os.environ.get("PATH", "")}
    return subprocess.run(["bash", "-c", script], cwd=root, env=env, capture_output=True, text=True)


def case_a_missing_or_short_evidence_part_fails_its_reader_before_it_extracts():
    """A part that never uploaded, or broke off, would otherwise extract part of the evidence and
    go unnoticed: the reader checks every part against the tarball's manifest first."""
    problems = 0
    for damage in ("missing", "short"):
        with tempfile.TemporaryDirectory() as root:
            done = _replay(root, True, damage)
            if done.returncode == 0 or "sweep-5-evidence.tar.part-aab" not in done.stderr \
                    or os.path.isdir(os.path.join(root, "published", "evidence")):
                problems += fail(f"the replay of a sweep with a {damage} part: exit {done.returncode}, "
                                 f"{done.stderr!r}")
        with tempfile.TemporaryDirectory() as root:
            _earlier_release(root, 52, "okio", split=True)
            release = _draft("sweep-5", "2026-10-02T00:00:00Z", 52, split=True)
            if damage == "missing":
                release["assets"] = [a for a in release["assets"] if not a["name"].endswith("aab")]
            else:
                with open(os.path.join(root, "asset-522.tar.gz"), "r+b") as handle:
                    handle.truncate(100)
            done = _sweep_completion_merge(root, [release], {})
            if done.returncode == 0 or "sweep-5-evidence.tar.part-aab" not in done.stderr \
                    or os.path.exists(os.path.join(root, "gh-args")):
                problems += fail(f"a completion of a sweep with a {damage} part: exit "
                                 f"{done.returncode}, {done.stderr!r}")
    return problems


def case_the_replay_reads_a_sweep_s_evidence_from_its_tarball_or_its_parts():
    problems = 0
    for split in (False, True):
        with tempfile.TemporaryDirectory() as root:
            done = _replay(root, split)
            if done.returncode or "'logs/demo/kept.txt'" not in done.stdout or \
                    "'results/demo.json'" not in done.stdout:
                problems += fail(f"the replay of a {'split' if split else 'one-tarball'} sweep: "
                                 f"exit {done.returncode}, {done.stdout} {done.stderr}")
    return problems


def _sweep_completion_plan(tier, only, completes, changed=(), reachable=True, workflow="sweep",
                           outputs=None):
    """sweep.yml's plan step for a completion: its exit code, its output, and what it asked
    `sweep_corpus.py` for (None if nothing). `gh` names the earlier run's head commit, `git` the
    paths changed since it, and `bench/tier.py` is the real one. With a list for `outputs`, what
    the step handed the later jobs is appended to it."""
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        script = _sweep_step(handle.read(), "\n      - id: plan")
    with tempfile.TemporaryDirectory() as root:
        calls = os.path.join(root, "calls")
        stubs = {
            "gh": f'#!/bin/sh\necho "$*" >> "{root}/gh-calls"\necho "{workflow} 0ld5ha"\n',
            "git": "#!/bin/sh\ncase $1 in\n"
                   f"  cat-file) exit {0 if reachable else 1} ;;\n"
                   f"  diff) printf '%s\\n' {' '.join(changed)} ;;\nesac\n",
            "python3": "#!/bin/sh\ncase $* in\n"
                       f'  *sweep_corpus.py*) printf "%s\\n" "$@" > "{calls}"; echo "[]" ;;\n'
                       f'  *) exec "{sys.executable}" "$@" ;;\nesac\n',
        }
        for name, body in stubs.items():
            with open(os.path.join(root, name), "w", encoding="utf-8") as handle:
                handle.write(body)
            os.chmod(os.path.join(root, name), 0o755)
        env = {**os.environ, "PATH": root + os.pathsep + os.environ.get("PATH", ""),
               "TIER": tier, "BASE": "", "MAJOR": "false", "ONLY": only, "COMPLETES": completes,
               "GITHUB_OUTPUT": os.path.join(root, "output")}
        done = subprocess.run(["bash", "-c", script], cwd=os.path.dirname(os.path.dirname(WORKFLOWS)),
                              env=env, capture_output=True, text=True)
        asked = open(calls, encoding="utf-8").read().split() if os.path.exists(calls) else None
        asked_gh = os.path.exists(os.path.join(root, "gh-calls"))
        if outputs is not None and os.path.exists(env["GITHUB_OUTPUT"]):
            with open(env["GITHUB_OUTPUT"], encoding="utf-8") as handle:
                outputs.append(handle.read())
    return done.returncode, done.stdout + done.stderr, asked, asked_gh


def case_the_narrow_tier_plans_the_line_only_arm_alone():
    """`narrow` plans `sweep_corpus.py --narrow-plan` for `all` or the projects named, hands no
    project to the full tier's jobs, and refuses the input's default `demo`."""
    problems = 0
    for only, want in (("all", ["--narrow-line-only", "--narrow-plan"]),
                       ("mockito resilience4j", ["--narrow-plan", "--only", "mockito", "resilience4j"])):
        wrote = []
        code, output, asked, _ = _sweep_completion_plan("narrow", only, "", outputs=wrote)
        joined = " ".join(asked or [])
        if code or any(part not in (asked or []) for part in want) or "--set forcing/v1" not in joined \
                or not wrote or "projects=[]\n" not in wrote[0] or "narrow=[]\n" not in wrote[0] \
                or (only == "all" and "--only" in joined):
            problems += fail(f"narrow, only={only!r}: exit {code}, planned {asked}, handed on {wrote}, "
                             f"said {output!r}")
    for only in ("demo", ""):
        code, output, asked, _ = _sweep_completion_plan("narrow", only, "")
        if code == 0 or asked is not None or "narrow tier" not in output:
            problems += fail(f"narrow, only={only!r} was planned: exit {code}, {asked}, {output!r}")
    return problems


def case_a_completion_that_cannot_complete_is_refused_before_it_measures():
    """A completion re-runs some of an earlier full sweep's projects on the selector that run
    measured; anything else would cost hours of runners for a merge that must refuse."""
    problems = 0
    selector = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/select/Rule.java"
    mojo = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/AuditMojo.kt"
    for what, tier, only, completes, changed, reachable, needle in (
            ("the reduced arm", "reduced", "demo", "5", (), True, "tier reduced"),
            ("an auto tier", "auto", "demo", "5", (), True, "tier auto"),
            ("every project", "full", "all", "5", (), True, "only names"),
            ("no project", "full", "", "5", (), True, "only names"),
            ("a run id that is not one", "full", "demo", "5;x", (), True, "5;x"),
            ("a selector source changed", "full", "demo", "5", ("README.md", selector), True,
             selector),
            ("a head commit out of reach", "full", "demo", "5", (), False, "0ld5ha"),
            ("a mutation grammar changed", "full", "demo", "5", ("README.md", "bench/mutations.py"), True,
             "bench/mutations.py"),
            ("a revert grammar changed", "full", "demo", "5", ("bench/revert.py",), True,
             "bench/revert.py"),
            ("the Maven tier", "maven", "demo-maven", "5", (), True, "tier maven"),
            ("the Maven plugin changed", "full", "demo demo-maven", "5", ("README.md", mojo), True, mojo)):
        code, output, asked, asked_gh = _sweep_completion_plan(tier, only, completes, changed,
                                                               reachable)
        if code == 0 or asked is not None or needle not in output:
            problems += fail(f"a completion of {what}: exit {code}, planned {asked}, said {output!r}")
        if what == "a run id that is not one" and asked_gh:
            problems += fail("a run id that is not one reached gh")
    code, output, asked, _ = _sweep_completion_plan("full", "demo", "5", workflow="guards")
    if code == 0 or asked is not None or "not a sweep" not in output:
        problems += fail(f"a completion of another workflow's run: exit {code}, planned {asked}, said {output!r}")
    code, output, asked, _ = _sweep_completion_plan("full", "demo kafka", "5",
                                                    ("README.md", "bench/merge.py"))
    if code or asked is None or asked[asked.index("--only") + 1:asked.index("--print-commands")] != ["demo", "kafka"]:
        problems += fail(f"a completion on the earlier run's selector: exit {code}, planned {asked}, "
                         f"said {output!r}")
    # Only a Maven project's rows carry the Maven plugin's digest, so Gradle projects still join.
    code, output, asked, _ = _sweep_completion_plan("full", "demo kafka", "5", (mojo,))
    if code or asked is None:
        problems += fail(f"a completion of Gradle projects after a Maven plugin change: exit {code}, "
                         f"planned {asked}, said {output!r}")
    return problems


def case_a_change_to_the_maven_plugin_alone_sweeps_the_maven_projects():
    """An auto tier of `maven` is the full arm of the Maven projects, whatever `only` holds. A
    selector tier keeps its plan and warns that the Maven projects' figures aged with it."""
    problems = 0
    mojo = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/AuditMojo.kt"
    detection = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/ChangeDetection.kt"
    for only in ("demo", "all", ""):
        wrote = []
        code, output, asked, _ = _sweep_completion_plan("auto", only, "", (mojo, "README.md"),
                                                        outputs=wrote)
        if (code or asked is None or "--only" in asked or "--arm full --build maven" not in " ".join(asked)
                or not wrote or "tier=full\n" not in wrote[0] or mojo not in output
                or "::warning::" in output):
            problems += fail(f"the Maven plugin alone, only={only!r}: exit {code}, planned {asked}, "
                             f"handed on {wrote}, said {output!r}")
    # Asked for by hand, whatever moved and with no word of what did.
    for only in ("demo", "all", ""):
        wrote = []
        code, output, asked, _ = _sweep_completion_plan("maven", only, "", (detection,), outputs=wrote)
        if (code or asked is None or "--only" in asked or "--arm full --build maven" not in " ".join(asked)
                or wrote != ["tier=full\nisolated=paired\nbudget=off\nordered=off\nprojects=[]\nnarrow=[]\n"]
                or "::warning::" in output or "moved" in output):
            problems += fail(f"tier=maven, only={only!r}: exit {code}, planned {asked}, handed on {wrote}, "
                             f"said {output!r}")
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        if not re.search(r"^        options: \[auto, .*\bmaven\b.*\]\n        default: auto$", handle.read(), re.M):
            problems += fail("a dispatch cannot choose tier maven")
    selection = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/select/Selector.java"
    session = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/CaptureSession.java"
    # What moved, `only`, the tier it is, the arm planned (None: no sweep), whether it warns. A
    # full sweep of every project includes the Maven projects, so it has nothing to warn of.
    for changed, only, tier, arm, warned in (
            ((mojo, detection), "demo", "reduced", "reduced", True),
            ((detection,), "demo", "reduced", "reduced", False),
            ((mojo, selection), "demo", "replay", None, True),
            ((mojo, session), "demo", "full", "full", True),
            ((mojo, session), "all", "full", "full", False),
            ((mojo, session), "", "full", "full", False)):
        wrote = []
        code, output, asked, _ = _sweep_completion_plan("auto", only, "", changed, outputs=wrote)
        warning = [line for line in output.splitlines() if line.startswith("::warning::")]
        planned = None if asked is None else " ".join(asked)
        if (code or (planned is None) is not (arm is None) or "--build" in (planned or "")
                or (arm and f"--arm {arm}" not in planned)
                or wrote != [f"tier={tier}\nisolated={'paired' if tier == 'full' else 'off'}\n"
                             f"budget=off\nordered=off\nprojects=[]\nnarrow=[]\n"] or bool(warning) is not warned
                or (warned and not (mojo in warning[0] and "tier=maven" in warning[0]))):
            problems += fail(f"a selector change over {changed}, only={only!r}: exit {code}, "
                             f"planned {asked}, handed on {wrote}, said {output!r}")
    code, output, asked, _ = _sweep_completion_plan("auto", "demo", "", ("README.md",))
    if code or asked is not None or "tier: none" not in output:
        problems += fail(f"a change outside both: exit {code}, planned {asked}, said {output!r}")
    return problems


def _sweep_completion_merge(root, releases, missing_after):
    """sweep.yml's merge step for run 7, which completes run 5 by re-running demo. `releases` is what
    the releases API lists, each asset served from `asset-<id>.tar.gz`; the stubbed `merge.py`
    reports `missing_after` as missing from the completed sweep."""
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        script = _sweep_step(handle.read(), "\n      - name: merge, and attach to a draft release")
    bin_dir, bench = os.path.join(root, "bin"), os.path.join(root, "bench")
    os.makedirs(bin_dir)
    os.makedirs(bench)
    shutil.copy(os.path.join(os.path.dirname(WORKFLOWS), "..", "bench", "sweep_parts.py"), bench)
    shutil.copy(os.path.join(os.path.dirname(WORKFLOWS), "..", "bench", "progress.py"), bench)
    with open(os.path.join(root, "releases.json"), "w", encoding="utf-8") as handle:
        json.dump(releases, handle)
    with open(os.path.join(bin_dir, "gh"), "w", encoding="utf-8") as handle:
        # The listing through the real jq, as gh's --jq would apply it; an asset by its id.
        handle.write(f"#!{sys.executable}\nimport shutil\n{_release_stub(root)}"
                     f"elif args[0] == 'api':\n"
                     f"    shutil.copyfileobj(open({root!r} + '/asset-' + args[-1].rsplit('/', 1)[1] + '.tar.gz', 'rb'), sys.stdout.buffer)\n"
                     f"if args[:2] == ['release', 'create']:\n"
                     f"    json.dump(args, open({root!r} + '/gh-args', 'w'))\n")
    os.chmod(os.path.join(bin_dir, "gh"), 0o755)
    with open(os.path.join(bench, "merge.py"), "w", encoding="utf-8") as handle:
        handle.write(f"import json, os, sys\njson.dump(sys.argv[1:], open({root!r} + '/merge-args', 'w'))\n"
                     "os.makedirs('merged', exist_ok=True)\n"
                     f"json.dump({{'missing': {missing_after!r}}}, open('merged/sweep.json', 'w'))\n")
    record = os.path.join(root, "downloaded", "record-demo", "demo")
    state = os.path.join(root, "state")
    os.makedirs(record)
    os.makedirs(os.path.join(state, "results"))
    os.makedirs(os.path.join(state, "logs", "evidence"))
    with open(os.path.join(record, "accepted.json"), "w", encoding="utf-8") as handle:
        json.dump({"slices": [[]]}, handle)
    with open(os.path.join(state, "results", "demo.json"), "w", encoding="utf-8") as handle:
        handle.write("{}")
    subprocess.run(["tar", "-czf", os.path.join(record, "state.tar.gz"), "-C", state, "results",
                    "logs"], check=True)
    shard = os.path.join(root, "downloaded", "shard-demo-1-of-1")
    os.makedirs(os.path.join(shard, "demo"))
    os.makedirs(os.path.join(shard, "evidence"))
    with open(os.path.join(shard, "demo", "shard-1-of-1.json"), "w", encoding="utf-8") as handle:
        handle.write("{}")
    open(os.path.join(shard, "evidence", "e.tar.gz"), "w").close()
    env = {**os.environ, "PATH": bin_dir + os.pathsep + os.environ.get("PATH", ""),
           "PLAN": json.dumps([{"project": "demo"}]), "MISSING": "[]", "ARM": "full", "RUN": "7",
           "COMPLETES": "5", "REPO": "o/r"}
    return subprocess.run(["bash", "-c", script], cwd=root, env=env, capture_output=True, text=True)


def _earlier_release(root, asset, project, split=False, tag="sweep-5"):
    """An earlier run's release holding one merged project and its evidence: in one tarball, or
    with `split`, the evidence in two parts, assets `asset * 10 + 1` and `+ 2`, which the
    tarball's manifest lists."""
    tree = os.path.join(root, f"tree-{asset}")
    for directory in (f"art/{project}", "evidence", "merged"):
        os.makedirs(os.path.join(tree, directory))
    open(os.path.join(tree, "art", project, "accepted.json"), "w").close()
    open(os.path.join(tree, "merged", f"{project}.json"), "w").close()
    os.makedirs(os.path.join(tree, "kept", project))
    with open(os.path.join(tree, "kept", project, "kept.txt"), "w") as handle:
        handle.write("evidence " * 1000)
    subprocess.run(["tar", "-czf", os.path.join(tree, "evidence", f"{project}.tar.gz"), "-C",
                    os.path.join(tree, "kept"), project], check=True)
    if split:
        evidence = subprocess.run(["tar", "-cf", "-", "-C", tree, "evidence"], check=True,
                                  capture_output=True).stdout
        half = len(evidence) // 2
        with open(os.path.join(tree, "evidence-parts.tsv"), "w", encoding="utf-8") as manifest:
            for k, suffix, part in ((1, "aaa", evidence[:half]), (2, "aab", evidence[half:])):
                with open(os.path.join(root, f"asset-{asset * 10 + k}.tar.gz"), "wb") as handle:
                    handle.write(part)
                manifest.write(f"{tag}-evidence.tar.part-{suffix}\t{len(part)}\t"
                               f"{hashlib.sha256(part).hexdigest()}\n")
    subprocess.run(["tar", "-czf", os.path.join(root, f"asset-{asset}.tar.gz"), "-C", tree, "art",
                    "merged"] + (["evidence-parts.tsv"] if split else ["evidence"]), check=True)


def _draft(tag, created, asset, draft=True, split=False):
    # The parts listed out of order: only their names say which comes first.
    parts = [{"name": f"{tag}-evidence.tar.part-aab", "id": asset * 10 + 2},
             {"name": f"{tag}-evidence.tar.part-aaa", "id": asset * 10 + 1}] if split else []
    return {"tag_name": tag, "draft": draft, "created_at": created,
            "assets": [{"name": "notes.txt", "id": asset + 100}, *parts,
                       {"name": f"{tag}.tar.gz", "id": asset}]}


def _published(root, run):
    """What a merge published for `run`: its tarball's listing and its evidence parts' listing."""
    listed = subprocess.run(["tar", "-tzf", os.path.join(root, f"sweep-{run}.tar.gz")], check=True,
                            capture_output=True, text=True).stdout.split()
    parts = sorted(name for name in os.listdir(root) if name.startswith(f"sweep-{run}-evidence.tar.part-"))
    evidence = b"".join(open(os.path.join(root, name), "rb").read() for name in parts)
    evidence = subprocess.run(["tar", "-tf", "-"], input=evidence, check=True,
                              capture_output=True).stdout.decode().split()
    return listed, parts, evidence


def case_a_completion_publishes_both_runs_from_the_earlier_runs_newest_draft():
    """Each merge attempt of a run adds a draft under one tag; the newest saw the most artifacts.
    The completed release holds both runs' projects and evidence, since the replay job reads it
    alone. The earlier run's evidence is read from its tarball or, from a newer sweep, its parts."""
    problems = 0
    for split in (False, True):
        # Not listed newest first, so only the dates say which draft is the newest.
        releases = [_draft("sweep-6", "2026-10-03T00:00:00Z", 6, split=split),
                    _draft("sweep-5", "2026-10-01T00:00:00Z", 51, split=split),
                    _draft("sweep-5", "2026-10-02T00:00:00Z", 52, split=split),
                    _draft("sweep-5", "2026-10-04T00:00:00Z", 53, draft=False, split=split)]
        with tempfile.TemporaryDirectory() as root:
            for asset, project in ((51, "stale"), (52, "okio"), (53, "published"), (6, "other")):
                _earlier_release(root, asset, project, split, "sweep-6" if asset == 6 else "sweep-5")
            done = _sweep_completion_merge(root, releases, {})
            if done.returncode:
                problems += fail(f"a completion's merge failed: {done.stdout} {done.stderr}")
                continue
            merged = json.load(open(os.path.join(root, "merge-args")))
            if merged[-2:] != ["--completes", "previous"]:
                problems += fail(f"merge.py was not told what it completes: {merged}")
            listed, _, evidence = _published(root, 7)
            projects = sorted({path.split("/")[1] for path in listed
                               if path.startswith("art/") and path.count("/") > 1})
            if projects != ["demo", "okio"]:
                problems += fail(f"the completed release's art/ holds {projects}, not demo and okio")
            if "evidence/okio.tar.gz" not in evidence:
                problems += fail(f"the completion of a {'split' if split else 'one-tarball'} sweep "
                                 f"lacks the earlier run's evidence: {evidence}")
            created = json.load(open(os.path.join(root, "gh-args")))
            title = created[created.index("--title") + 1]
            if title != "Benchmark sweep 7 (full arm, completes 5)":
                problems += fail(f"a complete completion is titled {title!r}")
    with tempfile.TemporaryDirectory() as root:
        _earlier_release(root, 52, "okio")
        done = _sweep_completion_merge(root, [_draft("sweep-5", "2026-10-02T00:00:00Z", 52)],
                                       {"kafka": "its record job failed"})
        created = json.load(open(os.path.join(root, "gh-args")))
        title, notes = created[created.index("--title") + 1], created[created.index("--notes") + 1]
        if title != "Benchmark sweep 7 (full arm, completes 5, PARTIAL)" or \
                "kafka=its record job failed" not in notes:
            problems += fail(f"a completion still short of kafka: {title!r} {notes!r}")
    return problems


def case_a_completion_of_a_run_with_no_draft_is_refused_and_publishes_nothing():
    with tempfile.TemporaryDirectory() as root:
        _earlier_release(root, 6, "other")
        done = _sweep_completion_merge(root, [_draft("sweep-6", "2026-10-03T00:00:00Z", 6),
                                              _draft("sweep-5", "2026-10-03T00:00:00Z", 5, draft=False)],
                                       {})
        if done.returncode == 0 or "run 5" not in done.stdout + done.stderr:
            return fail(f"a completion of a run with no draft: exit {done.returncode}, {done.stdout!r}")
        if os.path.exists(os.path.join(root, "gh-args")) or os.path.exists(os.path.join(root, "merge-args")):
            return fail("a completion of a run with no draft merged or created a release")
    return 0


def case_a_record_job_archives_the_checkout_the_plan_names():
    """A project measured in another's clone has no `checkouts/<its name>`: a record job archiving
    that path fails, and its slices get nothing to measure."""
    problems = 0
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        record = _job(handle.read(), "record")
    if "CHECKOUT: ${{ fromJSON(inputs.project).checkout }}" not in record:
        problems += fail("the record job does not take its checkout from the plan")
    if '"$CHECKOUT"' not in record or "checkouts/$NAME" in record:
        problems += fail("the record job does not archive the checkout the plan names")
    return problems


def _record_step(root, published, budget_skipped="", exits=0, **more):
    """sweep-project.yml's record step for demo, `run.py` and `shard.py` stubbed; with `published`,
    the last full sweep has rows for demo, and `budget_skipped` is its file's skip of the
    budget arm, under a paired one; `exits` is `run.py`'s exit status. What `shard.py` was asked, and the step's outputs."""
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        script = _sweep_step(handle.read(), "\n      - name: record and cut into slices")
    bin_dir, bench = os.path.join(root, "bin"), os.path.join(root, "bench")
    os.makedirs(bin_dir)
    os.makedirs(bench)
    with open(os.path.join(bench, "machine_sampler.sh"), "w", encoding="utf-8") as handle:
        handle.write("#!/bin/sh\nexit 0\n")
    os.chmod(os.path.join(bench, "machine_sampler.sh"), 0o755)
    with open(os.path.join(bin_dir, "python3"), "w", encoding="utf-8") as handle:
        handle.write("#!/bin/sh\ncase $1 in\n"
                     "  bench/run.py) mkdir -p bench/logs/demo bench/logs/evidence bench/results "
                     "bench/checkouts/demo; echo '{}' > bench/logs/demo/accepted.json; "
                     f"echo '{{}}' > bench/results/demo.json; exit {exits} ;;\n"
                     f'  bench/shard.py) printf "%s\\n" "$@" > "{root}/shard-args"; echo "[1,2,3]" ;;\n'
                     f'  -c) case $2 in *budget_capture_skipped*) echo "{budget_skipped}" ;; esac ;;\n'
                     "esac\n")
    os.chmod(os.path.join(bin_dir, "python3"), 0o755)
    temp = os.path.join(root, "temp")
    os.makedirs(os.path.join(temp, "last-sweeps", "1"))
    if published:
        open(os.path.join(temp, "last-sweeps", "1", "demo.json"), "w").close()
    env = {**os.environ, "PATH": bin_dir + os.pathsep + os.environ.get("PATH", ""),
           "NAME": "demo", "ARGS": '["bench/projects/demo.toml"]', "CHECKOUT": "checkouts/demo",
           "FACTOR": "", "RUNNER_TEMP": temp, "GITHUB_OUTPUT": os.path.join(root, "output"),
           "BUDGET": "paired", **more}
    done = subprocess.run(["bash", "-c", script], cwd=root, env=env, capture_output=True, text=True)
    asked = open(os.path.join(root, "shard-args")).read().split() \
        if os.path.exists(os.path.join(root, "shard-args")) else None
    outputs = dict(line.split("=", 1) for line in open(env["GITHUB_OUTPUT"]).read().splitlines()) \
        if os.path.exists(env["GITHUB_OUTPUT"]) else {}
    return done, asked, outputs, os.path.join(temp, "last-sweeps")


def case_the_ordered_runs_are_off_unless_asked_and_reach_the_slices_and_the_merge():
    """`ordered=paired` of a full run that measures rows prices the slices for it, asks each slice's
    shared pass for it and the merge for its figure; without it none of the three is asked."""
    problems = 0
    for inputs, wanted in (({"tier": "full"}, "off"), ({"tier": "full", "ORDERED": "paired"}, "paired"),
                           ({"tier": "reduced", "ORDERED": "paired"}, "off"),
                           ({"tier": "full", "ORDERED": "paired", "REPLAY_ONLY": "true", "COMMITS": "8"}, "off")):
        wrote = []
        _sweep_plan(inputs.pop("tier"), "demo", outputs=wrote, **inputs)
        if f"ordered={wanted}\n" not in wrote[0]:
            problems += fail(f"a plan of {inputs} hands on {wrote}, not ordered={wanted}")
    try:
        _sweep_plan("full", "demo", ORDERED="both")
        problems += fail("the plan accepted ordered=both")
    except subprocess.CalledProcessError:
        pass
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        sweep = handle.read()
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        project = handle.read()
    for job, needed in (("plan", "      ordered: ${{ steps.plan.outputs.ordered }}\n"),
                        ("plan", "          ORDERED: ${{ inputs.ordered }}\n"),
                        ("merge", "          ORDERED: ${{ needs.plan.outputs.ordered }}\n")):
        if needed not in _job(sweep, job):
            problems += fail(f"sweep.yml's {job} job lacks {needed.strip()!r}")
    if "      ordered: ${{ needs.plan.outputs.ordered }}\n" not in _job(sweep, "project") \
            or project.count("          ORDERED: ${{ inputs.ordered }}\n") != 2:
        problems += fail("the plan's ordered runs do not reach the record job and the slices")
    slice_step = _sweep_step(project, "\n      - name: measure this slice")
    for ordered in ("paired", "off", None):
        with tempfile.TemporaryDirectory() as root:
            env = {} if ordered is None else {"ORDERED": ordered}
            done, asked, _, _ = _record_step(root, False, "", **env)
            priced = asked is not None and "--ordered" in asked
        with tempfile.TemporaryDirectory() as root:
            _stub(root, "python3", f"import sys\nopen({os.path.join(root, 'asked')!r}, 'w').write(' '.join(sys.argv[1:]))\n")
            os.makedirs(os.path.join(root, "bench", "logs", "demo"))
            os.makedirs(os.path.join(root, "record", "demo"))
            _stub(os.path.join(root, "bench"), "machine_sampler.sh", "")
            with tarfile.open(os.path.join(root, "record", "demo", "state.tar.gz"), "w:gz"):
                pass
            _run_step(slice_step, cwd=root, RUNNER_TEMP=root, NAME="demo", SHARD="1/2",
                      PATH=root + os.pathsep + os.environ["PATH"],
                      ARGS='["bench/projects/demo.toml", "--recapture"]', **env)
            asked = open(os.path.join(root, "asked")).read().split() if os.path.exists(os.path.join(root, "asked")) else []
        with tempfile.TemporaryDirectory() as root:
            _recorded(root, "okio", 1, (1,))
            _sweep_merge(root, ("okio",), ordered=ordered or "")
            merged = json.load(open(os.path.join(root, "merge-args")))
        if "--shard" not in asked or not priced == ("--ordered" in asked) == ("--ordered" in merged) == (ordered == "paired"):
            problems += fail(f"ordered={ordered}: priced {priced}, the slice was asked {asked}, the merge {merged}")
    return problems


def case_a_record_job_hands_its_slices_the_last_full_sweeps_whether_or_not_they_hold_it():
    problems = 0
    for published in (True, False):
        with tempfile.TemporaryDirectory() as root:
            done, asked, outputs, sweeps = _record_step(root, published)
            if done.returncode or asked is None:
                problems += fail(f"the record step failed: {done.stdout} {done.stderr}")
                continue
            priced = asked[asked.index("--last-sweeps") + 1] if "--last-sweeps" in asked else None
            if priced != sweeps:
                problems += fail(f"shard.py was asked {asked}, without the last sweeps in {sweeps}")
            if outputs.get("shards") != "[1,2,3]" or outputs.get("of") != "3":
                problems += fail(f"the record job hands its slices on as {outputs}")
            if not os.path.exists(os.path.join(root, "temp", "record", "demo", "state.tar.gz")):
                problems += fail("the record job archived no state under the runner's temp")
            timed = os.path.join(root, "temp", "shared-seconds")
            if not os.path.exists(timed) or not open(timed).read().strip().isdigit():
                problems += fail("the record job did not time its recording for the budget step")
    # A slice cut for a budget pass holds fewer rows; a project that skips the arm has none.
    for skipped, paired in (("", True), ("too long a build", False)):
        with tempfile.TemporaryDirectory() as root:
            done, asked, _, _ = _record_step(root, False, skipped)
        if done.returncode or asked is None or ("--budget" in asked) is not paired:
            problems += fail(f"budget skip {skipped!r}: shard.py was asked {asked}")
    return problems


def case_a_record_job_leaves_no_untracked_file_in_the_checkout_its_isolated_recording_builds():
    """The isolated recording's run.py refuses a checkout with an untracked file in it: every file
    the record job writes for an upload lies outside the checkout, so the tree stays as clean as the
    checkout left it. 0.6's dry run lost every project's isolated arm to `record/` and `replay/`."""
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        done, _, _, _ = _record_step(root, False)
        if done.returncode:
            problems += fail(f"the record step failed: {done.stdout} {done.stderr}")
        written = sorted(set(os.listdir(root)) - {"bench", "bin", "temp", "output", "shard-args"})
        if written:
            problems += fail(f"the record step wrote {written} into the checkout")
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        text = handle.read()
    for job in ("record", "replay"):
        for path in re.findall(r"^          path: (.*)$", _job(text, job) if f"\n  {job}:\n" in text else "",
                               re.M):
            if not path.startswith(("${{ runner.temp }}/", "~/", "bench/logs/")):
                problems += fail(f"the {job} job uploads {path}, inside the checkout")
    return problems


def _isolated_recording_exiting(root, code):
    """sweep-project.yml's isolated recording for demo, its run.py printing a line and exiting
    with `code`; the step's exit and output."""
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        script = _sweep_step(handle.read(), "\n      - name: record the isolated map")
    bin_dir, bench = os.path.join(root, "bin"), os.path.join(root, "bench", "projects")
    os.makedirs(bin_dir)
    os.makedirs(bench)
    open(os.path.join(bench, "demo.toml"), "w").close()
    with open(os.path.join(root, "bench", "machine_sampler.sh"), "w", encoding="utf-8") as handle:
        handle.write("#!/bin/sh\nexit 0\n")
    os.chmod(os.path.join(root, "bench", "machine_sampler.sh"), 0o755)
    real = shutil.which("python3")
    for name, body in (("python3", f'case $1 in\n  bench/run.py) echo "REFUSING: stand-in"; exit {code} ;;\n'
                                   f'  *) exec {real} "$@" ;;\nesac\n'),
                       ("timeout", 'shift 2\nexec "$@"\n')):
        with open(os.path.join(bin_dir, name), "w", encoding="utf-8") as handle:
            handle.write("#!/bin/sh\n" + body)
        os.chmod(os.path.join(bin_dir, name), 0o755)
    temp = os.path.join(root, "temp")
    os.makedirs(temp)
    with open(os.path.join(temp, "record-start"), "w", encoding="utf-8") as handle:
        handle.write(str(int(time.time())))
    env = {**os.environ, "PATH": bin_dir + os.pathsep + os.environ.get("PATH", ""), "NAME": "demo",
           "ARGS": '["bench/projects/demo.toml"]', "CHECKOUT": "checkouts/demo", "RUNNER_TEMP": temp,
           "GITHUB_OUTPUT": os.path.join(root, "output")}
    return subprocess.run(["bash", "-c", script], cwd=root, env=env, capture_output=True, text=True)


def case_an_isolated_recording_that_fails_is_not_reported_as_one_out_of_time():
    """A refusal or a crash of the isolated recording says that it failed, red on the run page; only
    `timeout`'s own exits are reported as the time running out. Neither fails the job."""
    problems = 0
    for code, said, red, cause, detail in (
            (1, "the isolated recording failed (exit 1)", True, "recording-failed",
             "exit 1: REFUSING: stand-in"),
            (124, "the isolated recording did not finish in", False, "out-of-time", "did not finish in"),
            (137, "the isolated recording did not finish in", False, "out-of-time", "did not finish in")):
        with tempfile.TemporaryDirectory() as root:
            done = _isolated_recording_exiting(root, code)
            outcome = os.path.join(root, "temp", "arms", "demo", "isolated.json")
            wrote = json.load(open(outcome, encoding="utf-8")) if os.path.exists(outcome) else {}
            if said not in done.stdout or (done.returncode != 0) != red:
                problems += fail(f"an isolated recording exiting {code}: step exit {done.returncode}, "
                                 f"{done.stdout!r}")
            if (wrote.get("arm"), wrote.get("status"), wrote.get("cause")) != (
                    "isolated", "not-measured", cause) \
                    or not str(wrote.get("cause_detail")).startswith(detail):
                problems += fail(f"an isolated recording exiting {code} wrote {wrote}")
    return problems


ARM_STEPS = ("record the budget map", "record the isolated map",
             "measure this slice against the isolated map", "measure this slice against the budget map")


def arm_outcome_problems(text):
    """Why an arm of sweep-project.yml could measure nothing and the merge not know why: a step
    that leaves without writing its outcome, a job that writes none when it fails, an outcome
    upload that a failed job skips or a re-run cannot replace, or an arm that waits on another it
    does not need."""
    problems = []
    for name in ARM_STEPS:
        if f"\n      - name: {name}\n" not in text:
            problems.append(f"{name}: the step is gone")
            continue
        lines = [line.strip() for line in _sweep_step(text, f"\n      - name: {name}").splitlines()
                 if line.strip() and not line.strip().startswith("#")]
        for at, line in enumerate(lines):
            if re.match(r"exit\b", line) and not lines[at - 1].startswith("outcome "):
                problems.append(f"{name}: {line!r} after {lines[at - 1]!r} writes no outcome")
        if not any(re.fullmatch(r'outcome "?\$?\w+"? ran', line) for line in lines):
            problems.append(f"{name}: an arm that ran does not say so")
    for job, cause in (("record", "record-failed"), ("shard", "slice-failed")):
        steps = (_job_block(text, job) or "").split("\n      - ")
        if not any("if: failure()" in step and f"--arg cause {cause}" in step for step in steps):
            problems.append(f"the {job} job names no arm when it fails")
    for job in ("record", "shard", "replay"):
        uploads = [step for step in (_job_block(text, job) or "").split("\n      - ")
                   if "upload-artifact@" in step and "name: arms-" in step]
        if len(uploads) != 1:
            problems.append(f"the {job} job uploads {len(uploads)} outcome artifacts, not one")
        for upload in uploads:
            for needed in ("if: ${{ !cancelled() }}", "overwrite: true", "continue-on-error: true"):
                if needed not in upload:
                    problems.append(f"the {job} job's outcome upload lacks {needed!r}")
    # Each of these runs before an arm that does not need it, and must not stop that arm.
    for name in ("record the budget map", "measure this slice against the isolated map"):
        if "        continue-on-error: true\n" not in _named_step(text, name):
            problems.append(f"{name}: a fault there stops the arms after it")
    return problems


def _arm_outcomes(folder):
    found = {}
    for name in sorted(os.listdir(folder)) if os.path.isdir(folder) else []:
        with open(os.path.join(folder, name), encoding="utf-8") as handle:
            data = json.load(handle)
        found[name[:-len(".json")]] = (data.get("status"), data.get("cause"), data.get("cause_detail"))
    return found


def case_no_log_s_last_line_read_as_a_cause_can_be_a_progress_line():
    """A step stalled and killed would otherwise report its last progress line as the cause."""
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        text = handle.read()
    reads = re.findall(r"[^\n]*\"\$RUNNER_TEMP/[^\"]+\.log\"[^\n]*\| tail -n 1[^\n]*", text)
    problems = sum(fail(f"sweep-project.yml reads a log's last line unfiltered: {line.strip()}")
                   for line in reads if "sed '/^progress: /d' \"$RUNNER_TEMP/" not in line)
    problems += sum(fail(f"sweep-project.yml reads a log's last line unfiltered: {line.strip()}")
                    for line in re.findall(r"[^\n]*tail -n 1 \"\$RUNNER_TEMP[^\n]*", text))
    if len(reads) < 9:
        problems += fail(f"sweep-project.yml reads {len(reads)} logs' last lines; this case expects 9 or more")
    return problems


PROGRESS_INIT = ".github/progress.init.gradle"


def case_each_long_test_suite_prints_progress_and_no_guest_build_sees_it():
    """The suite steps give the init script with -I; nothing installs it where a benchmark's guest
    builds would read it, or hands it to one."""
    problems = 0
    texts = {}
    for name in sorted(os.listdir(WORKFLOWS)):
        with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as handle:
            texts[name] = handle.read()
    expected = {"verify.yml": 3, "matrix.yml": 1, "release.yml": 5}
    for name, text in texts.items():
        given = len(re.findall(rf"-I {re.escape(PROGRESS_INIT)}\b", text))
        if given != expected.get(name, 0) or text.count(PROGRESS_INIT) != given:
            problems += fail(f"{name} names the progress init script {text.count(PROGRESS_INIT)} time(s), "
                             f"{given} as -I; expected {expected.get(name, 0)}")
        if re.search(r"init\.d[^\n]*progress|progress[^\n]*init\.d", text):
            problems += fail(f"{name} installs the progress init script into init.d")
    with open(os.path.join(os.path.dirname(WORKFLOWS), "ci.py"), encoding="utf-8") as handle:
        if "progress.init.gradle" in handle.read().replace(f'"{PROGRESS_INIT}"', ""):
            problems += fail("ci.py uses the progress init script beyond listing it")
    for line in texts["verify.yml"].splitlines() + texts["release.yml"].splitlines():
        if PROGRESS_INIT in line and not re.search(r":(plugin|maven):functionalTest|\bbuild\b", line):
            problems += fail(f"the progress init script is given to a step that runs no suite: {line.strip()}")
    return problems


def case_a_suite_step_starts_with_its_suite():
    """The long steps are named, and the step before each sharded suite or matrix cell builds what
    it needs, so the API's step start is the suite's start."""
    problems = 0
    with open(os.path.join(WORKFLOWS, "verify.yml"), encoding="utf-8") as handle:
        verify = handle.read()
    for job in ("functional-shard", "functional-gradle9-shard", "maven-shard"):
        block = _job_block(verify, job) or ""
        steps = [(step.split("\n", 1)[0][len("name: "):] if step.startswith("name: ") else "", step)
                 for step in block.split("\n      - ")[1:]]
        names = [name for name, _ in steps]
        if "run the suite's shard" not in names:
            problems += fail(f"verify.yml {job}: no step named `run the suite's shard`")
            continue
        at = names.index("run the suite's shard")
        warm, suite = steps[at - 1], steps[at]
        if warm[0] != "build what the suite runs on" or "./gradlew :" not in warm[1]:
            problems += fail(f"verify.yml {job}: the suite step does not follow its build step")
        elif not re.search(r"-Pyoriwake\.functional\.shard=", suite[1]) \
                or "-Pyoriwake.functional.shard" in warm[1] or "--build-cache" not in warm[1]:
            problems += fail(f"verify.yml {job}: the build step is sharded or the suite step is not")
    with open(os.path.join(WORKFLOWS, "matrix.yml"), encoding="utf-8") as handle:
        matrix = handle.read()
    warm = re.search(r"- name: build what the suite runs on\n((?:        [^\n]*\n)*)      - name: run the suite's shard\n",
                     _job_block(matrix, "cell") or "")
    suite = re.search(r"- name: run the suite's shard\n((?:        [^\n]*\n)*)", _job_block(matrix, "cell") or "")
    needed = ":plugin:functionalTestClasses :plugin:pluginUnderTestMetadata :plugin:publishAllPublicationsToBuildLocalRepository " \
             ":plugin:mergeSbom --"
    if not warm or not suite:
        problems += fail("matrix.yml: the cell's suite step does not follow a build of what it runs on")
    elif f"./gradlew {needed}" not in re.sub(r"\\\n\s*", "", warm.group(1)) or f"./gradlew {needed}" not in verify:
        problems += fail("matrix.yml: the build before the cell's suite builds other tasks than verify.yml's")
    else:
        properties = lambda step: sorted(re.findall(r"-P\S+", step))  # noqa: E731
        if properties(warm.group(1)) != properties(suite.group(1)) \
                or ":plugin:$TASK" in warm.group(1) or './gradlew ":plugin:$TASK" ' not in suite.group(1):
            problems += fail("matrix.yml: the build before the cell's suite runs the suite, or has other properties")
    with open(os.path.join(WORKFLOWS, "guards.yml"), encoding="utf-8") as handle:
        guards = handle.read()
    proving = [step for step in guards.split("\n      - ")
               if re.search(r"prove_guards\.py --mode \w+ [^\n]*--results", step)]
    if len(proving) < 3:
        problems += fail(f"guards.yml proves guards in {len(proving)} steps; this case expects 3")
    for step in proving:
        if not step.startswith("name: "):
            problems += fail(f"guards.yml proves guards in an unnamed step: {step.splitlines()[0]}")
    return problems


def case_a_failed_record_names_each_arm_it_leaves_unmeasured():
    """Run as the record job's failure step runs: each planned arm without an outcome gets one,
    the Maven and skipped arms by design, the rest with the record log's last line."""
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        script = _sweep_step(handle.read(), "\n      - name: name the arms a failed record leaves unmeasured")
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        def run(toml, written=None, first=None, **env):
            temp = os.path.join(root, "temp-" + str(len(os.listdir(root))))
            arms = os.path.join(temp, "arms", "p")
            os.makedirs(arms)
            if first:
                os.makedirs(os.path.join(temp, "bench", "logs", "p"))
                with open(os.path.join(temp, "bench", "logs", "p", "first-build.json"), "w", encoding="utf-8") as handle:
                    json.dump(first, handle)
            with open(os.path.join(temp, "record.log"), "w", encoding="utf-8") as handle:
                # A progress line last, as a capture's heartbeat leaves one: never the cause.
                handle.write("capturing p\nREFUSING: Central said 429\nprogress: p capture: 23 min\n")
            path = os.path.join(temp, "p.toml")
            with open(path, "w", encoding="utf-8") as handle:
                handle.write(toml)
            for arm, outcome in (written or {}).items():
                with open(os.path.join(arms, f"{arm}.json"), "w", encoding="utf-8") as handle:
                    json.dump(outcome, handle)
            settings = {"ISOLATED": "paired", "BUDGET": "paired", "REPLAY_ONLY": "false", "COMMITS": "8", **env}
            code = _run_step(script, cwd=temp, RUNNER_TEMP=temp, NAME="p", ARGS=json.dumps([path]), **settings)
            return code, _arm_outcomes(arms)
        failed = ("not-measured", "record-failed", "REFUSING: Central said 429")
        code, got = run('name = "p"\n')
        if code or got != {"shared": failed, "isolated": failed, "budget": failed, "replay": failed}:
            problems += fail(f"a Gradle project's failed record: {code} {got}")
        maven = "a Maven project, which has no isolated capture"
        code, got = run('name = "p"\nbuild = "maven"\n')
        if code or got != {"shared": failed, "isolated": ("by-design", "maven", maven),
                           "budget": ("by-design", "maven", maven), "replay": failed}:
            problems += fail(f"a Maven project's failed record: {code} {got}")
        code, got = run('name = "p"\nbudget_capture_skipped = "its recording is too long"\n', COMMITS="0")
        if code or got != {"shared": failed, "isolated": failed,
                           "budget": ("by-design", "skipped", "its recording is too long")}:
            problems += fail(f"a project that skips the budget arm: {code} {got}")
        code, got = run('name = "p"\nisolated_capture_skipped = "its tests share a server"\n', COMMITS="0")
        if code or got != {"shared": failed, "isolated": ("by-design", "skipped", "its tests share a server"),
                           "budget": failed}:
            problems += fail(f"a project that skips the isolated arm: {code} {got}")
        ran = {"status": "ran", "cause": None, "cause_detail": None}
        code, got = run('name = "p"\n', written={"budget": ran}, BUDGET="paired", ISOLATED="off", COMMITS="0")
        if code or got != {"shared": failed, "budget": ("ran", None, None)}:
            problems += fail(f"an arm already written was not left alone: {code} {got}")
        broken = ("project-broken", "fails-without-yoriwake", "REFUSING: Central said 429")
        code, got = run('name = "p"\n', BROKEN="true")
        if code or got != {"shared": broken, "isolated": broken, "budget": broken, "replay": broken}:
            problems += fail(f"a project broken without yoriwake too: {code} {got}")
        # A capture that yoriwake breaks as it broke the first build: the first build's word is the cause.
        for status, wanted in (("fails-only-with-yoriwake",
                                ("not-measured", "fails-only-with-yoriwake", "before-tests: no jar")),
                               ("ok", failed)):
            code, got = run('name = "p"\n', first={"status": status, "phase": "before-tests", "cause": "no jar"},
                            ISOLATED="off", BUDGET="off", COMMITS="0")
            if code or got != {"shared": wanted}:
                problems += fail(f"a failed record after a first build {status}: {code} {got}")
    return problems


def case_a_budget_slice_says_an_empty_pick_by_design_and_names_a_slice_of_no_paired_rows():
    """Run as the shard job's budget pass runs, over a run.py that exits as the case says."""
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        text = handle.read()
    problems = 0
    for step, prefix in (("measure this slice against the budget map", "budget"),
                         ("measure this slice against the isolated map", "isolated")):
        # The runner's coreutils `timeout`, which macOS lacks: the run alone, its status kept.
        script = "timeout(){ shift 2; \"$@\"; }\n" + _sweep_step(text, f"\n      - name: {step}")
        for code, last, wanted in (
                (4, "REFUSING: the budget map picked no test class to isolate",
                 (0, ("by-design", "empty-pick", "REFUSING: the budget map picked no test class to isolate"))),
                # A setup-forced stop (3) is a failure, never an empty pick.
                (3, "stopping: setup-forced", (3, ("not-measured", "recording-failed", "exit 3: stopping: setup-forced"))),
                (1, "no paired rows: the paired results hold 1 row(s), 1 stalled",
                 (1, ("not-measured", "no-paired-rows", "no paired rows: the paired results hold 1 row(s), 1 stalled"))),
                (1, "Traceback: boom", (1, ("not-measured", "recording-failed", "exit 1: Traceback: boom")))):
            if prefix == "isolated" and code == 4:
                wanted = (4, ("not-measured", "recording-failed", f"exit 4: {last}"))
            with tempfile.TemporaryDirectory() as temp:
                bench = os.path.join(temp, "bench")
                os.makedirs(os.path.join(bench, "logs", "p"))
                with open(os.path.join(bench, "machine_sampler.sh"), "w", encoding="utf-8") as handle:
                    handle.write("#!/bin/sh\n")
                os.chmod(os.path.join(bench, "machine_sampler.sh"), 0o755)
                with open(os.path.join(bench, "run.py"), "w", encoding="utf-8") as handle:
                    # A progress line last: the outcome names the line before it.
                    handle.write(f"import sys\nprint('measuring')\nprint({last!r})\n"
                                 f"print('progress: p slice 2/3: [#######-------------] 1/3 rows, 1 min')\n"
                                 f"sys.exit({code})\n")
                state = os.path.join(temp, prefix, "p")
                os.makedirs(state)
                subprocess.run(["tar", "-czf", os.path.join(state, "state.tar.gz"), "-C", bench, "logs"], check=True)
                with open(os.path.join(temp, "slice-start"), "w", encoding="utf-8") as handle:
                    handle.write(str(int(time.time())))
                status = _run_step(script, cwd=temp, RUNNER_TEMP=temp, NAME="p", ARGS=json.dumps(["p.toml"]),
                                   CHECKOUT="checkouts/p", SHARD="2/3", SLICE="shard-2-of-3.json")
                got = (status, _arm_outcomes(os.path.join(temp, "arms", "p")).get(f"{prefix}-2-of-3"))
                if got != wanted:
                    problems += fail(f"{prefix} slice, run.py exit {code} ({last}): {got}, not {wanted}")
    return problems


def case_a_completion_keeps_this_run_s_files_of_a_project_it_redid():
    """Run as the merge step copies the earlier release's projects in: one this run merged keeps
    this run's files alone, every other earlier project comes along whole."""
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        text = handle.read()
    found = re.search(r"\n( *)(for kept in previous/art/\*/; do\n.*?\n\1done)\n", text, re.S)
    if not found:
        return fail("sweep.yml's merge step no longer copies the earlier release's projects one by one")
    script = "\n".join(line[len(found.group(1)):] for line in (found.group(1) + found.group(2)).splitlines())
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        files = {"art/okio/recording.json": "new", "art/okio/shard-1-of-1.json": "new",
                 "previous/art/okio/recording.json": "old", "previous/art/okio/isolated-shard-1-of-2.json": "old",
                 "previous/art/demo/recording.json": "old", "previous/art/demo/arms/budget.json": "old",
                 "art/demo/arms/isolated.json": "new",
                 "previous/art/kafka/arms/shared.json": "old", "art/kafka/arms/shared.json": "new"}
        for path, content in files.items():
            os.makedirs(os.path.dirname(os.path.join(root, path)), exist_ok=True)
            with open(os.path.join(root, path), "w", encoding="utf-8") as handle:
                handle.write(content)
        if _run_step("mkdir -p art\n" + script, cwd=root):
            return fail("the copy of the earlier projects failed")
        got = {}
        for at, _, names in os.walk(os.path.join(root, "art")):
            for name in names:
                with open(os.path.join(at, name), encoding="utf-8") as handle:
                    got[os.path.relpath(os.path.join(at, name), root)] = handle.read()
        wanted = {"art/okio/recording.json": "new", "art/okio/shard-1-of-1.json": "new",
                  "art/demo/recording.json": "old", "art/demo/arms/budget.json": "old",
                  "art/kafka/arms/shared.json": "old"}
        if got != wanted:
            problems += fail(f"the release's art after a completion: {got}")
    return problems


def case_a_budget_recording_that_picked_nothing_is_skipped_by_design_once():
    """Run as the record job's budget step runs: an empty last pick, read from the results or
    refused with exit 4, is by design and gives the slices no budget map; a pick of a class ran."""
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        text = handle.read()
    script = "timeout(){ shift 2; \"$@\"; }\n" + _sweep_step(text, "\n      - name: record the budget map")
    if "steps.budget.outputs.picked == 'true'" not in (_job_block(text, "record") or "").split("steps:")[0]:
        return fail("the record job hands its slices a budget map whatever its pick")
    problems = 0
    late = script.replace("began=$SECONDS", "began=$((SECONDS - 99999))")
    if late == script:
        problems += fail("the budget step no longer times its recording")
    for code, picked, recordings, wanted_outcome, wanted_output, written, wanted_status in (
            (0, 0, "4", ("by-design", "empty-pick"), "recorded=true\n", True, 0),
            (0, 2, "4", ("ran", ""), "picked=true\nrecorded=true\n", True, 0),
            (4, 0, "1", ("by-design", "empty-pick"), "", True, 0),
            # No pick file at all is not an empty pick: the plugin never took the budget.
            (0, 0, "4", ("not-measured", "recording-failed"), "", False, 1),
            # Out of time is `timeout`'s exit, or a kill once the time is up (the green one here).
            (124, 0, "1", ("not-measured", "out-of-time"), "", True, 0),
            (137, 0, "1", ("not-measured", "recording-failed"), "", True, 1),
            (137, 0, "1", ("not-measured", "out-of-time"), "", True, 0)):
        with tempfile.TemporaryDirectory() as temp:
            bench = os.path.join(temp, "bench")
            for folder in ("results", "logs/p.budget", "checkouts/p/.gradle/yoriwake"):
                os.makedirs(os.path.join(bench, folder))
            with open(os.path.join(bench, "results", "p.json"), "w", encoding="utf-8") as handle:
                json.dump({"capture_seconds": 60}, handle)
            with open(os.path.join(bench, "machine_sampler.sh"), "w", encoding="utf-8") as handle:
                handle.write("#!/bin/sh\n")
            os.chmod(os.path.join(bench, "machine_sampler.sh"), 0o755)
            with open(os.path.join(bench, "run.py"), "w", encoding="utf-8") as handle:
                handle.write("import json, sys\n"
                             f"json.dump({{'capture_picked_classes': {picked}, 'capture_pick_written': {written}}}, "
                             "open('bench/results/p.budget.json', 'w'))\n"
                             f"print('REFUSING: the budget recording picked no test class')\nsys.exit({code})\n")
            with open(os.path.join(temp, "p.toml"), "w", encoding="utf-8") as handle:
                handle.write('name = "p"\n')
            with open(os.path.join(temp, "record-start"), "w", encoding="utf-8") as handle:
                handle.write(str(int(time.time())))
            output = os.path.join(temp, "output")
            open(output, "w").close()
            status = _run_step(late if code == 137 and wanted_status == 0 else script, cwd=temp, RUNNER_TEMP=temp,
                               GITHUB_OUTPUT=output, NAME="p",
                               ARGS=json.dumps(["p.toml"]), CHECKOUT="checkouts/p", ISOLATED="off",
                               RECORDINGS=recordings)
            outcome = _arm_outcomes(os.path.join(temp, "arms", "p")).get("budget")
            with open(output, encoding="utf-8") as handle:
                wrote = handle.read()
            if status != wanted_status or (outcome or ())[:2] != wanted_outcome or wrote != wanted_output:
                problems += fail(f"run.py exit {code}, {picked} picked over {recordings} recording(s): "
                                 f"{status} {outcome} {wrote!r}")
    return problems


def case_every_arm_of_a_sweep_project_says_how_it_ended():
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        text = handle.read()
    problems = sum(fail(f"sweep-project.yml: {problem}") for problem in arm_outcome_problems(text))
    for edited, expected in (
        (text.replace('            outcome budget not-measured too-few-minutes', '            true', 1),
         "writes no outcome"),
        (text.replace("          outcome isolated ran\n", "", 1), "does not say so"),
        (text.replace("--arg cause slice-failed", "--arg cause other", 1), "shard job names no arm"),
        (re.sub(r"(/arms/\n          if-no-files-found: ignore\n)          overwrite: true\n", r"\1", text, count=1),
         "lacks 'overwrite: true'"),
        (re.sub(r"(      - name: record the budget map\n(?:        .*\n)*?)        continue-on-error: true\n",
                r"\1", text, count=1), "stops the arms after it"),
    ):
        if edited == text:
            problems += fail(f"the fixture edit for {expected!r} no longer applies to sweep-project.yml")
        elif not any(expected in problem for problem in arm_outcome_problems(edited)):
            problems += fail(f"an edited sweep-project.yml was not reported for {expected!r}")
    return problems


def _plan_steps(root, fetched, factor):
    """sweep.yml's steps that fetch the last full sweeps and plan a full sweep of every project,
    `last_sweeps.py` and `sweep_corpus.py` stubbed; the fetch leaves demo's file when `fetched`."""
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        text = handle.read()
    scripts = [_sweep_step(text, "\n      - name: fetch the last full sweeps' results"),
               _sweep_step(text, "\n      - id: plan")]
    _stub(root, "python3", f"""import os, sys
if sys.argv[1].endswith("last_sweeps.py"):
    out = sys.argv[sys.argv.index("--out") + 1]
    if not {fetched}:
        raise SystemExit(1)
    os.makedirs(os.path.join(out, "1"))
    open(os.path.join(out, "1", "demo.json"), "w").close()
elif sys.argv[1].endswith("sweep_corpus.py"):
    open({os.path.join(root, "asked")!r}, "w").write("\\n".join(sys.argv[2:]))
    print("[]")
""")
    temp = os.path.join(root, "temp")
    os.makedirs(temp)
    env = {**os.environ, "PATH": root + os.pathsep + os.environ.get("PATH", ""), "RUNNER_TEMP": temp,
           "GITHUB_REPOSITORY": "o/r", "GITHUB_OUTPUT": os.path.join(root, "output"), "BRANCH": "main",
           "TIER": "full", "ONLY": "all", "FACTOR": factor, "COMPLETES": "", "REPLAY_ONLY": "false",
           "MAJOR": "false", "COMMITS": "8", "ISOLATED": "paired", "BUDGET": "paired", "RECORDINGS": "1"}
    return [subprocess.run(["bash", "-c", script], cwd=root, env=env, capture_output=True, text=True)
            for script in scripts]


def case_a_sweep_is_planned_from_the_last_full_sweeps_and_without_them():
    problems = 0
    for fetched, factor in ((True, ""), (False, "2")):
        with tempfile.TemporaryDirectory() as root:
            _, planned = _plan_steps(root, fetched, factor)
            directory = os.path.join(root, "temp", "last-sweeps")
            asked = open(os.path.join(root, "asked")).read().split("\n") if planned.returncode == 0 else []
            if planned.returncode or "--last-sweeps" not in asked \
                    or asked[asked.index("--last-sweeps") + 1] != directory \
                    or asked[asked.index("--factor") + 1] != (factor or "1.5"):
                problems += fail(f"last sweeps {'fetched' if fetched else 'not fetched'}: exit "
                                 f"{planned.returncode}, {asked}, {planned.stderr}")
            # The upload after it takes the directory, which a failed fetch leaves too.
            if not os.path.exists(os.path.join(directory, "source.txt")):
                problems += fail("a failed fetch leaves no directory to hand to the record jobs")
    with open(os.path.join(WORKFLOWS, "sweep.yml"), encoding="utf-8") as handle:
        plan = _job_block(handle.read(), "plan") or ""
    with open(os.path.join(WORKFLOWS, "sweep-project.yml"), encoding="utf-8") as handle:
        record = _job_block(handle.read(), "record") or ""
    handed = re.search(r"uses: actions/upload-artifact@.*\n        with:\n          name: (\S+)\n(?:.*\n)*?"
                       r"          path: \$\{\{ runner\.temp \}\}/last-sweeps/\n", plan)
    if not handed or f"          name: {handed.group(1)}\n" not in record:
        problems += fail("the record jobs do not download the last sweeps the plan job uploads")
    fetch = plan[plan.index("- name: fetch the last full sweeps' results"):plan.index("- id: plan")]
    if "continue-on-error: true" not in fetch or "actions: read" not in plan:
        problems += fail("the fetch of the last sweeps can stop a sweep, or may not read them")
    return problems


def job_summary_problems(text):
    """Each setup-gradle step that would write its summary on a passing job.

    The action writes one by default for every job, so a run of many jobs buries the run's own
    summary under them; `on-failure` keeps the one that explains a failed build, and `never` is for
    jobs whose builds fail by design, where a failed build says nothing.
    """
    lines = text.splitlines()
    problems = []
    for number, line in enumerate(lines):
        if "gradle/actions/setup-gradle@" not in line:
            continue
        indent = len(line) - len(line.lstrip())
        step = []
        for later in lines[number + 1:]:
            if later.strip() and len(later) - len(later.lstrip()) <= indent:
                break
            step.append(later.strip())
        if not any(entry in ("add-job-summary: on-failure", "add-job-summary: never") for entry in step):
            problems.append(f"line {number + 1}: setup-gradle does not set add-job-summary to on-failure or never")
    return problems


def case_every_setup_gradle_step_writes_its_summary_only_when_it_can_explain_a_failure():
    problems = 0
    for name in sorted(n for n in os.listdir(WORKFLOWS) if n.endswith((".yml", ".yaml"))):
        with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as handle:
            for problem in job_summary_problems(handle.read()):
                problems += fail(f"{name} {problem}")
    return problems


def case_a_setup_gradle_step_that_writes_its_summary_on_success_is_reported():
    problems = 0
    setup = "      - uses: gradle/actions/setup-gradle@0123456789012345678901234567890123456789 # v6.4.0\n"
    after = "      - run: ./gradlew build\n        with:\n          add-job-summary: never\n"
    for setting in ("on-failure", "never"):
        text = setup + f"        with:\n          cache-read-only: true\n          add-job-summary: {setting}\n"
        if job_summary_problems(text + after):
            problems += fail(f"a step set to {setting} was reported: {job_summary_problems(text + after)}")
    for label, text in (("no input", setup), ("always", setup + "        with:\n          add-job-summary: always\n")):
        found = job_summary_problems("jobs:\n" + text + after)
        if found != ["line 2: setup-gradle does not set add-job-summary to on-failure or never"]:
            problems += fail(f"a step with {label} gave {found}")
    if job_summary_problems("jobs:\n  scan:\n    steps:\n      - run: true\n"):
        problems += fail("a workflow that sets no Gradle up was reported")
    return problems


def _junit(root, artifact, cases, name="TEST-a.xml"):
    """One artifact's JUnit file: `cases` maps a test name to None (passed), "skipped", or a
    failure message."""
    path = os.path.join(root, artifact)
    os.makedirs(path, exist_ok=True)
    body = ""
    for test, outcome in cases.items():
        inner = ("<skipped/>" if outcome == "skipped"
                 else f'<failure message="{outcome}">trace</failure>' if outcome else "")
        body += f'<testcase classname="dev.demo.{test.split(".")[0]}" name="{test.split(".")[1]}">{inner}</testcase>'
    with open(os.path.join(path, name), "w", encoding="utf-8") as handle:
        handle.write(f'<?xml version="1.0"?><testsuite name="s">{body}</testsuite>')


SUMMARY_WORKFLOW = """name: verify
on: push
jobs:
  changes:
    name: what changed
    runs-on: ubuntu-latest
  functional-shard:
    name: functional (shard ${{ matrix.shard }}/2)
    needs: changes
  functional:
    name: functional
    needs: [changes, functional-shard]
"""


def _summary(root, results, run_url=None, artifacts="results"):
    needs = {job: {"result": result, "outputs": {}} for job, result in results.items()}
    return run_summary.summary(SUMMARY_WORKFLOW, needs, os.path.join(root, artifacts), run_url)


GREEN = {"changes": "success", "functional-shard": "success", "functional": "success"}


def case_a_green_run_summarises_every_job_and_each_suites_shards():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        _junit(os.path.join(root, "results"), "functional-linux-functionalTest-1-of-2",
               {"AlphaTest.one": None, "AlphaTest.two": "skipped"})
        _junit(os.path.join(root, "results"), "functional-linux-functionalTest-2-of-2", {"BetaTest.one": None})
        text = _summary(root, GREEN, "https://example.org/run/1")
    for expected in ("## verify: success", "[The run](https://example.org/run/1)", "| what changed | success |",
                     "| functional (shard */2) | success |", "| functional | success |",
                     "| functional-linux-functionalTest | 2/2 | 3 | 0 | 1 |"):
        if expected not in text:
            problems += fail(f"a green run's summary lacks {expected!r}:\n{text}")
    if "What failed" in text:
        problems += fail(f"a green run's summary has a failure section:\n{text}")
    return problems


def case_a_failed_run_names_the_job_the_test_and_the_shard_that_left_nothing():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        _junit(os.path.join(root, "results"), "functional-linux-functionalTest-1-of-2",
               {"AlphaTest.one": "expected &lt;1&gt; | got 2&#10;at line 3", "AlphaTest.two": None})
        text = _summary(root, {**GREEN, "functional-shard": "failure", "functional": "failure"})
    for expected in ("## verify: failure", "| functional (shard */2) | failure |",
                     "| functional-linux-functionalTest | 1/2 | 2 | 1 | 0 |", "- job functional: failure",
                     "- functional-linux-functionalTest: shard 2 of 2 left no results",
                     "- functional-linux-functionalTest: AlphaTest.one: expected &lt;1&gt; \\| got 2\n"):
        if expected not in text:
            problems += fail(f"a failed run's summary lacks {expected!r}:\n{text}")
    if "at line 3" in text:
        problems += fail("a failure message's later lines were listed")
    return problems


def case_a_run_that_kept_shards_names_the_run_each_came_from():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        for index, run in ((1, 90), (2, 100)):
            path = os.path.join(root, "results", "guards-joined", f"guards-every-{index}-of-2")
            os.makedirs(path)
            with open(os.path.join(path, "full.json"), "w", encoding="utf-8") as handle:
                json.dump({"guards": [{"label": f"g{index}", "suite": "unit", "outcome": "fired"}]}, handle)
            with open(os.path.join(path, "source.json"), "w", encoding="utf-8") as handle:
                json.dump({"run": run, "head": "b"}, handle)
        # The run's own shard 2, and the kept shard 1 again, beside the joined ones.
        shutil.copytree(os.path.join(root, "results", "guards-joined", "guards-every-2-of-2"),
                        os.path.join(root, "results", "guards-every-2-of-2"))
        shutil.copytree(os.path.join(root, "results", "guards-joined", "guards-every-1-of-2"),
                        os.path.join(root, "results", "guards-reused", "guards-every-1-of-2"))
        text = _summary(root, GREEN)
    for expected in ("| guards-every: full | unit | 2/2 | 2 | 0 |", "| guards-every-1-of-2 | 90 |",
                     "| guards-every-2-of-2 | 100 |"):
        if expected not in text:
            problems += fail(f"a run that kept shards lacks {expected!r}:\n{text}")
    if "left no results" in text:
        problems += fail(f"a kept shard was read as missing:\n{text}")
    return problems


def case_a_guard_that_did_not_fire_is_counted_and_listed():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        _guard_shard(root, 1, 2, {"a": "fired", "b": "nothing caught"}, 3)
        _guard_shard(root, 2, 2, {"c": "fired"}, 3)
        text = _summary(root, GREEN, artifacts="shards")
    for expected in ("| guards-pr: changed | unit | 2/2 | 2 | 1 |",
                     "- guards-pr: changed, shard 1/2: b: nothing caught"):
        if expected not in text:
            problems += fail(f"a guard run's summary lacks {expected!r}:\n{text}")
    return problems


def case_failure_detail_stops_at_twenty_lines_and_counts_the_rest():
    with tempfile.TemporaryDirectory() as root:
        _junit(os.path.join(root, "results"), "cell-linux-8.14-21", {f"T.t{n}": "boom" for n in range(25)})
        text = _summary(root, GREEN)
    listed = [line for line in text.splitlines() if line.startswith("- cell-linux-8.14-21: T.")]
    if len(listed) != 20 or "- and 5 more" not in text:
        return fail(f"25 failing cases gave {len(listed)} listed:\n{text}")
    return 0


def case_an_unreadable_file_is_a_line_not_an_exit_code():
    import contextlib
    import io
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        _junit(os.path.join(root, "results"), "functional-linux-functionalTest-1-of-1", {"AlphaTest.one": None})
        with open(os.path.join(root, "results", "functional-linux-functionalTest-1-of-1", "TEST-b.xml"), "w",
                  encoding="utf-8") as handle:
            handle.write("<testsuite><testcase")
        workflow = os.path.join(root, "verify.yml")
        with open(workflow, "w", encoding="utf-8") as handle:
            handle.write(SUMMARY_WORKFLOW)
        out = io.StringIO()
        saved = {name: os.environ.pop(name, None) for name in ("GITHUB_STEP_SUMMARY", "NEEDS")}
        try:
            os.environ["NEEDS"] = json.dumps({"changes": {"result": "success"}})
            with contextlib.redirect_stdout(out):
                code = run_summary.main([workflow, os.path.join(root, "results")])
            target = os.path.join(root, "summary.md")
            os.environ["GITHUB_STEP_SUMMARY"] = target
            with contextlib.redirect_stdout(io.StringIO()) as quiet:
                run_summary.main([workflow, os.path.join(root, "results")])
            with open(target, encoding="utf-8") as handle:
                written = handle.read()
        finally:
            for name, value in saved.items():
                os.environ.pop(name, None)
                if value is not None:
                    os.environ[name] = value
    if code != 0:
        problems += fail(f"a malformed results file made the summary exit {code}")
    if "functional-linux-functionalTest-1-of-1/TEST-b.xml: not read" not in out.getvalue():
        problems += fail(f"the malformed file is not named:\n{out.getvalue()}")
    if "## verify: success" not in written or quiet.getvalue():
        problems += fail("with GITHUB_STEP_SUMMARY set, the summary was not written there alone")
    return problems


def case_skipped_and_cancelled_jobs_and_no_results_are_said_as_such():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        text = _summary(root, {"changes": "success", "functional-shard": "cancelled", "functional": "skipped",
                               "elsewhere": "success"})
    for expected in ("## verify: cancelled", "| functional (shard */2) | cancelled |", "| functional | skipped |",
                     "| elsewhere | success |", "No test or guard results", "- job functional (shard */2): cancelled"):
        if expected not in text:
            problems += fail(f"the summary lacks {expected!r}:\n{text}")
    return problems


def case_a_push_to_main_names_the_run_it_reused_or_why_none():
    problems = 0
    for reused in ("reused [run 7](https://example.org/run/7) of pull request #9 at cccccccc, which tested this "
                   "tree: gradle not run again", "nothing reused: 0 pull requests merged as aaaaaaaa"):
        needs = {"changes": {"result": "success", "outputs": {"reused": reused}}}
        with tempfile.TemporaryDirectory() as root:
            text = run_summary.summary(SUMMARY_WORKFLOW, needs, os.path.join(root, "results"))
        if f"\n{reused}\n" not in text:
            problems += fail(f"the summary lacks {reused!r}:\n{text}")
    with tempfile.TemporaryDirectory() as root:
        if "reused" in _summary(root, GREEN):
            problems += fail("a run with no reuse answer says something of one")
    return problems


def _ran(name, conclusion, started, completed, steps=(("Run tests", "success"),), number=7):
    """A job as GitHub lists it; its times are hours of one day."""
    return {"id": number, "name": name, "conclusion": conclusion, "runner_id": 7 if steps else 0,
            "started_at": f"2026-12-29T{started:02}:00:00Z", "completed_at": f"2026-12-29T{completed:02}:00:00Z",
            "html_url": f"https://example.org/job/{number}", "steps": [{"name": step, "conclusion": end} for step, end in steps]}


RED_SUITE = (("Set up job", "success"), ("run the suite's shard", "failure"), ("collect", "skipped"))
SHARD_JOB, SHARD_RESULTS = "linux / Gradle 8.14 / JDK 21 / shard 3 of 8", "cell-linux-8.14-21-3-of-8"


def case_what_passed_only_on_a_repeat_is_named():
    problems = 0
    flaky, other = ("dev.demo.AlphaTest", "one(File)"), ("dev.demo.AlphaTest", "two(File)")

    def told(*attempts, name=SHARD_JOB):
        """`attempts` are (conclusion, the results it left or None, its steps): what the summary of the
        last one says. Results of \"expired\" are an artifact GitHub no longer has."""
        jobs, artifacts = [], []
        for number, (conclusion, results, steps) in enumerate(attempts, 1):
            jobs.append([_ran(name, conclusion, number * 2, number * 2 + 1, steps),
                         _ran("another job", "success", 1, 2)])
            if results is not None:
                artifacts.append({"name": run_summary.results_artifact(name), "created_at": f"2026-12-29T{number * 2:02}:30:00Z",
                                  "results": results})
        return run_summary.repeats(jobs, artifacts, lambda a: None if a["results"] == "expired" else a["results"])

    named = f"{SHARD_RESULTS}: AlphaTest.one(File) failed in attempt 1 and passed in attempt 2"
    green = ("success", {flaky: "passed", other: "passed"}, RED_SUITE[:1])
    red = ("failure", {flaky: "failed", other: "passed"}, RED_SUITE)
    for what, attempts, expected in (
        ("a test that passed on the repeat", (red, green), [named]),
        ("a test that failed in both", (red, red), []),
        ("a test that failed twice", (red, red, green),
         [f"{SHARD_RESULTS}: AlphaTest.one(File) failed in attempts 1 and 2 and passed in attempt 3"]),
        ("a test that passed beside a new failure", (red, ("failure", {flaky: "passed", other: "failed"}, RED_SUITE)), [named]),
        ("a test the repeat did not run", (red, ("success", {other: "passed"}, RED_SUITE[:1])),
         [f"{SHARD_RESULTS}: AlphaTest.one(File) failed in attempt 1 and is missing in attempt 2"]),
        ("a repeat that left no results", (red, ("failure", None, RED_SUITE)), []),
        ("a job that left no results", (("cancelled", None, RED_SUITE), green),
         [f"{SHARD_JOB} ended as cancelled in attempt 1, in the step 'run the suite's shard', left no test results, so what failed "
          "there is not known, and passed in attempt 2: https://example.org/job/7"]),
        ("a job stopped beside a failed test", (("cancelled", {flaky: "failed"}, RED_SUITE), green),
         [f"{SHARD_JOB} ended as cancelled in attempt 1, in the step 'run the suite's shard', has more wrong than the failed tests in "
          "its results, and passed in attempt 2: https://example.org/job/7", named]),
        ("a failed test beside a file cut short", (("failure", {flaky: "failed", ("", "TEST-b.xml"): "unread"}, RED_SUITE), green),
         [f"{SHARD_JOB} ended as failure in attempt 1, in the step 'run the suite's shard', has more wrong than the failed tests in "
          "its results, and passed in attempt 2: https://example.org/job/7", named]),
        ("a job that left results without a failure", (("failure", {other: "passed"}, RED_SUITE), green),
         [f"{SHARD_JOB} ended as failure in attempt 1, in the step 'run the suite's shard', has no failed test in its results, "
          "and passed in attempt 2: https://example.org/job/7"]),
        ("a job no machine took", (("cancelled", None, ()), green), []),
        ("expired results", (("failure", "expired", RED_SUITE), green),
         [f"{SHARD_JOB} ended as failure in attempt 1, whose results have expired: what failed there is not known"]),
        ("a job without a failed test, red again", (("failure", {other: "passed"}, RED_SUITE), red), []),
        ("one attempt", (red,), []),
    ):
        if (found := told(*attempts)) != expected:
            problems += fail(f"{what} gave {found}")
    # The unit build uploads its results only when it fails.
    found = told(red, ("success", None, RED_SUITE[:1]), name="unit and agent suites (build)")
    if found != ["test-results-linux-unit: AlphaTest.one(File) failed in attempt 1 and passed in attempt 2"]:
        problems += fail(f"a unit test that passed on a repeat gave {found}")
    # A job that only says another failed is not named, and one that was not repeated is no attempt of its own.
    for step in run_summary.GATES:
        if found := told(("failure", None, ((step, "failure"),)), green, name="every cell ran what its label says"):
            problems += fail(f"a job that failed in the step {step!r} gave {found}")
    # The comparison of the cells fails for a job no machine took, which a failed step before it does not
    # always say; where every other job passed, the cells themselves disagreed.
    for beside, expected in ((NO_MACHINE, 0), (_ran("another job", "success", 1, 2), 1)):
        compared = _ran("every cell ran what its label says", "failure", 3, 4, steps=(("check every cell", "failure"),))
        after = _ran("every cell ran what its label says", "success", 5, 6)
        found = run_summary.repeats([[beside, compared], [beside, after]], [], lambda _: {})
        if len(found) != expected:
            problems += fail(f"a red comparison beside {beside['name']} gave {found}")
    kept = _ran(SHARD_JOB, "success", 1, 2)
    if found := run_summary.repeats([[kept], [dict(kept)]], [], lambda _: {}):
        problems += fail(f"a job kept from the first attempt gave {found}")
    texts = [open(os.path.join(WORKFLOWS, name), encoding="utf-8").read() for name in ("matrix.yml", "verify.yml")]
    for step in (*run_summary.GATES, run_summary.COMPARES):
        if not any(f"- name: {step}\n" in text for text in texts):
            problems += fail(f"no job of matrix.yml or verify.yml has the step {step!r}")
    return problems


def case_a_results_file_cut_short_is_read_as_such():
    with tempfile.TemporaryDirectory() as root:
        _junit(root, "a", {"AlphaTest.one": "boom", "AlphaTest.two": "skipped", "AlphaTest.three": None})
        with open(os.path.join(root, "a", "TEST-b.xml"), "w", encoding="utf-8") as handle:
            handle.write("<testsuite><testcase")
        with open(os.path.join(root, "a", "TEST-c.xml"), "w", encoding="utf-8") as handle:
            handle.write('<testsuite><testcase classname="dev.demo.AlphaTest" name="four"><error/></testcase></testsuite>')
        found = run_summary.case_statuses(root)
    alpha = "dev.demo.AlphaTest"
    expected = {(alpha, "one"): "failed", (alpha, "two"): "skipped", (alpha, "three"): "passed",
                (alpha, "four"): "failed", ("", "TEST-b.xml"): "unread"}
    return 0 if found == expected else fail(f"the results were read as {found}")


def case_a_repeat_s_finding_warns_in_the_matrix_and_is_a_line_in_verify():
    problems = 0
    lines = ["cell-a: T.one%0A::error::x\n::error::y failed"]
    if run_summary.warnings_of(lines) != [
            "::warning title=passed on a repeat::cell-a: T.one%250A::error::x%0A::error::y failed"]:
        problems += fail(f"a name with a command in it left {run_summary.warnings_of(lines)}")
    for count in (9, 10, 11, 30):
        left = run_summary.warnings_of([f"t{n}" for n in range(count)])
        if len(left) != min(count, 10) or (count > 10 and f"{count - 9} more" not in left[-1]):
            problems += fail(f"{count} findings left {left}")
    with tempfile.TemporaryDirectory() as root:
        text = run_summary.summary(SUMMARY_WORKFLOW, {}, root, None, lines)
        if "### Not green at the first attempt\n\n- cell-a: T.one%0A::error::x ::error::y failed\n" not in text:
            problems += fail(f"the summary does not list it:\n{text}")
        if "first attempt" in run_summary.summary(SUMMARY_WORKFLOW, {}, root):
            problems += fail("a summary without a repeat speaks of one")
    saved = run_summary.repeats_of
    run_summary.repeats_of = lambda repository, run, attempt: [f"{repository} {run} {attempt}"]
    environment = {"GITHUB_REPOSITORY": "o/r", "GITHUB_RUN_ID": "5", "GITHUB_SERVER_URL": "https://github.com", "NEEDS": "{}"}
    try:
        for mode, attempt, listed, warned in ((None, 2, False, False), ("list", 2, True, False), ("warn", 2, True, True),
                                              ("warn", 1, False, False)):
            out = io.StringIO()
            with tempfile.TemporaryDirectory() as root, contextlib.redirect_stdout(out):
                workflow = os.path.join(root, "w.yml")
                with open(workflow, "w", encoding="utf-8") as handle:
                    handle.write(SUMMARY_WORKFLOW)
                with unittest.mock.patch.dict(os.environ, {**environment, "GITHUB_RUN_ATTEMPT": str(attempt)}):
                    os.environ.pop("GITHUB_STEP_SUMMARY", None)
                    run_summary.main([workflow, root] + (["--repeats", mode] if mode else []))
            if attempt == 1 and "o/r 5" in out.getvalue():
                problems += fail(f"the first attempt was compared with none: {out.getvalue()!r}")
            if ("- o/r 5 2" in out.getvalue()) is not listed or ("::warning title=passed on a repeat::o/r 5 2" in out.getvalue()) is not warned:
                problems += fail(f"--repeats {mode} at attempt {attempt} printed {out.getvalue()!r}")
    finally:
        run_summary.repeats_of = saved
    # Nothing GitHub says can turn the summary red.
    def refused(path, key):
        raise subprocess.CalledProcessError(1, "gh", stderr="HTTP 403: no access\n")
    saved, run_summary.api = run_summary.api, refused
    try:
        found = run_summary.repeats_of("o/r", "5", 2)
    finally:
        run_summary.api = saved
    if found != ["what failed before attempt 2 could not be read: HTTP 403: no access"]:
        problems += fail(f"an answer GitHub refused gave {found}")
    for name, mode in (("matrix.yml", "warn"), ("verify.yml", "list")):
        with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as handle:
            block = _job_block(handle.read(), "run-summary")
        if f"run_summary.py .github/workflows/{name} results --repeats {mode}\n" not in block \
                or "      actions: read\n" not in block or "GH_TOKEN: ${{ github.token }}" not in block:
            problems += fail(f"{name}: run-summary cannot read the run's earlier attempts, or does not {mode}")
    return problems


def case_each_results_artifact_is_found_by_its_job_s_name():
    """A job or an artifact renamed alone would leave what its repeat made green unnamed."""
    problems, seen = 0, set()
    for workflow in ("matrix.yml", "verify.yml"):
        with open(os.path.join(WORKFLOWS, workflow), encoding="utf-8") as handle:
            text = handle.read()
        for job in re.findall(r"^  ([\w-]+):$", text.split("\njobs:\n", 1)[1], re.M):
            if job == "run-summary":
                continue
            block = _job_block(text, job)
            title = re.search(r"^    name: (.+)$", block, re.M)
            for name in re.findall(r"upload-artifact@[^\n]*\n(?:        [^\n]*\n)*?          name: ((?:functional|cell|test-results)-[^\n]+)", block):
                # Each expression gets a value of the kind it has: a shard's number, a system, a version.
                values = {"shard": "3", "shards": "8", "os": "macos", "gradle": "9.8.0", "jdk": "25"}
                fill = lambda text: re.sub(r"\$\{\{ matrix\.(?:\w+\.)?(\w+) \}\}", lambda found: values[found.group(1)], text)  # noqa: E731
                seen.add(job)
                if run_summary.results_artifact(fill(title.group(1))) != fill(name):
                    problems += fail(f"{workflow} {job}: {fill(title.group(1))!r} gives "
                                     f"{run_summary.results_artifact(fill(title.group(1)))}, not {fill(name)}")
    if seen != {"unit", "cell", "build", "maven-shard", "functional-shard", "functional-gradle9-shard", "build-windows"}:
        problems += fail(f"the jobs with test results are {sorted(seen)}")
    return problems


NOT_ACQUIRED = "The job was not acquired by Runner of type hosted even after multiple attempts"


def _repeatable(*jobs, attempt=1, conclusion="failure"):
    return {"status": "completed", "conclusion": conclusion, "run_attempt": attempt}, list(jobs), {3: [NOT_ACQUIRED]}


NO_MACHINE = _ran("build a map on macos", "cancelled", 1, 2, steps=(), number=3)
GATED = _ran("every cell ran what its label says", "failure", 3, 4, steps=(("every job succeeded", "failure"),), number=4)


def case_only_a_run_with_a_job_no_runner_took_is_repeated():
    """The jobs are those of a matrix run whose macOS jobs got no machine in three attempts."""
    problems = 0
    red = _ran(SHARD_JOB, "failure", 1, 2, steps=RED_SUITE, number=5)
    green = _ran("unit suites on linux", "success", 1, 2, number=6)
    skipped = {**_ran("select on ${{ matrix.os }}", "skipped", 1, 1, steps=()), "runner_id": None}
    stopped = _ran("unit suites on macos", "cancelled", 1, 2, steps=RED_SUITE, number=3)
    for what, given, expected in (
        ("a map's job and a red shard", _repeatable(NO_MACHINE, red, green, skipped, GATED), (True, [red])),
        ("a select alone, at the second attempt", _repeatable(NO_MACHINE, green, GATED, attempt=2), (True, [])),
        ("a select alone, at the third", _repeatable(NO_MACHINE, green, attempt=3), (True, [])),
        ("a select alone, seen by the comparison of the cells", _repeatable(NO_MACHINE, green, _ran(
            "every cell ran what its label says", "failure", 3, 4, steps=(("check every cell", "failure"),), number=4)), (True, [])),
        ("a run a person cancelled", _repeatable(NO_MACHINE, green, conclusion="cancelled"), (False, [])),
        ("a red test alone", _repeatable(red, green, GATED), (False, [])),
        ("a job stopped in a step", _repeatable(stopped, green), (False, [])),
        ("a job a machine took and that left no step", _repeatable({**NO_MACHINE, "runner_id": 7}), (False, [])),
        ("a skipped job with the annotation", _repeatable({**NO_MACHINE, "conclusion": "skipped"}), (False, [])),
        ("a job without the annotation", (*_repeatable(NO_MACHINE)[:2], {3: ["Canceled"]}), (False, [])),
        ("the fifth attempt", _repeatable(NO_MACHINE, attempt=5), (True, [])),
        ("the sixth attempt", _repeatable(NO_MACHINE, attempt=6), (False, [])),
    ):
        if (found := repeat.decide(*given)) != expected:
            problems += fail(f"{what} gave {found}")
    if repeat.describe(red) != f"{SHARD_JOB} ended as failure in the step 'run the suite's shard' and is repeated too: " \
                               "https://example.org/job/5":
        problems += fail(f"a red job is described as {repeat.describe(red)!r}")
    return problems


def case_a_repeat_waits_for_its_run_and_asks_again():
    problems = 0
    red = _ran("a\r\n::error::b%0A", "failure", 1, 2, steps=RED_SUITE, number=5)
    ended = lambda attempt, conclusion="failure": {"status": "completed", "conclusion": conclusion, "run_attempt": attempt}  # noqa: E731
    going = {"status": "in_progress", "conclusion": None, "run_attempt": 2}
    dropped = subprocess.CalledProcessError(1, "gh", stderr="HTTP 502\n")

    def play(answers, jobs, refused=0):
        """The attempts repeated and what was printed, GitHub answering for the run and for an attempt's
        jobs in turn, and refusing the first `refused` repeats."""
        calls, out, left = [], io.StringIO(), list(answers)
        now, jobs = [0.0], {number: listed if isinstance(listed, tuple) else (listed,) for number, listed in jobs.items()}

        def next_of(waiting):
            answer, rest = waiting[0], waiting[1:] or waiting[:1]
            if isinstance(answer, Exception):
                return rest, answer
            return rest, [answer]

        def api(path, key):
            nonlocal left
            if "/annotations" in path:
                return [[{"message": NOT_ACQUIRED}]]
            if "/jobs" in path:
                number = int(re.search(r"attempts/(\d+)/", path).group(1))
                jobs[number], answer = next_of(jobs[number])
                if isinstance(answer, list):
                    return answer[0]
            else:
                left, answer = next_of(left)
                if isinstance(answer, list):
                    return answer
            raise answer

        def rerun(path):
            calls.append(path)
            if len(calls) <= refused:
                raise subprocess.CalledProcessError(1, "gh", stderr="HTTP 403: already running\n")

        clock = type("Clock", (), {"monotonic": staticmethod(lambda: now[0]),
                                   "sleep": staticmethod(lambda seconds: now.__setitem__(0, now[0] + seconds))})
        with unittest.mock.patch.multiple(repeat, api=api, rerun=rerun, time=clock), contextlib.redirect_stdout(out), \
                unittest.mock.patch.dict(os.environ, {"GITHUB_REPOSITORY": "o/r"}):
            os.environ.pop("GITHUB_STEP_SUMMARY", None)
            code = repeat.main("9", "1")
        return code, calls, out.getvalue()

    path = "repos/o/r/actions/runs/9"
    for what, answers, jobs, repeated, said in (
        ("a repeat that passed", [ended(1), going, dropped, going, ended(2, "success")], {1: [NO_MACHINE, red], 2: []}, 1,
         "::warning title=repeat::a%0D%0A::error::b%250A ended as failure"),
        ("a repeat without a machine again", [ended(1), ended(1), going, ended(2), ended(3, "success")],
         {1: [NO_MACHINE], 2: [NO_MACHINE], 3: []}, 2, "attempt 3 is not repeated"),
        ("a repeat that left a red test", [ended(1), ended(2)], {1: [NO_MACHINE], 2: [red]}, 1, "attempt 2 is not repeated"),
        ("a run somebody repeated", [ended(2)], {}, 0, "attempt 1 was already repeated"),
        ("a run started again at the same number", [{**ended(1), "status": "in_progress"}], {1: [NO_MACHINE]}, 0,
         "attempt 1 was already repeated"),
        ("an answer that is no JSON", [ended(1), ValueError("no JSON"), ended(2, "success")], {1: [NO_MACHINE], 2: []}, 1,
         "attempt 2 is not repeated"),
        ("a run repeated while this waited", [going], {}, 0, "attempt 1 was already repeated"),
        ("a repeat that never ends", [ended(1), going], {1: [NO_MACHINE]}, 1, "re-run the failed jobs by hand: https://github.com/o/r/actions/runs/9"),
        ("jobs GitHub did not list at first", [ended(1), ended(2), ended(3, "success")],
         {1: [NO_MACHINE], 2: (dropped, [NO_MACHINE]), 3: []}, 2, "attempt 3 is not repeated"),
        ("a run GitHub did not show at first", [dropped, ended(1), ended(2, "success")], {1: [NO_MACHINE], 2: []}, 1,
         "attempt 2 is not repeated"),
        ("a repeat a person asked for first", [ended(1), going, ended(2, "success")], {1: [NO_MACHINE], 2: []}, (1, 1),
         "attempt 2 is not repeated"),
        ("a repeat refused once", [ended(1), ended(1), ended(2, "success")], {1: [NO_MACHINE], 2: []}, (2, 1),
         "attempt 2 is not repeated"),
        ("a repeat refused for good", [ended(1)], {1: [NO_MACHINE]}, (3, 3), "::warning title=repeat::GitHub did not repeat attempt 1"),
    ):
        repeated, refused = repeated if isinstance(repeated, tuple) else (repeated, 0)
        code, calls, out = play(answers, jobs, refused)
        if code != 0 or calls != [path] * repeated or said not in out:
            problems += fail(f"{what}: exit {code}, repeated {calls}, said {out!r}")
    # GitHub keeps ten warnings of a step: every failure is on the job's page.
    with tempfile.TemporaryDirectory() as root:
        page, out = os.path.join(root, "summary.md"), io.StringIO()
        many = [_ran(f"shard {n}", "failure", 1, 2, steps=RED_SUITE) for n in range(14)]
        with unittest.mock.patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": page}), contextlib.redirect_stdout(out):
            repeat.name_others(many)
        with open(page, encoding="utf-8") as handle:
            listed = handle.read().splitlines()
        warned = out.getvalue().splitlines()
        if len(listed) != 14 or len(warned) != 10 or "5 more failed jobs" not in warned[-1]:
            problems += fail(f"14 failed jobs: {len(listed)} on the page, warnings {warned}")
    return problems


def case_the_repeat_workflow_runs_the_default_branch_s_code_for_the_matrix_alone():
    """Its token can start runs, so nothing of the run it looks at is checked out or downloaded."""
    problems = 0
    with open(os.path.join(WORKFLOWS, "repeat.yml"), encoding="utf-8") as handle:
        text = handle.read()
    with open(os.path.join(WORKFLOWS, "matrix.yml"), encoding="utf-8") as handle:
        name = re.search(r"^name: (.+)$", handle.read(), re.M).group(1)
    for needed, why in (
        (f"  workflow_run:\n    workflows: [{name}]\n    types: [completed]\n", "it does not follow the matrix's runs alone"),
        ("\npermissions:\n  contents: read\n\n", "its token can write outside its job"),
        ("    permissions:\n      contents: read\n      actions: write\n      checks: read\n    steps:\n", "its job's token"),
        ("          ref: ${{ github.event.repository.default_branch }}\n          persist-credentials: false\n", "its checkout"),
        ("  group: repeat-${{ github.event.workflow_run.id }}\n  cancel-in-progress: false\n", "two may judge one run at once"),
        ("    if: >-\n      github.event.workflow_run.conclusion == 'failure' && github.event.workflow_run.event == 'workflow_dispatch'\n"
         "      && startsWith(github.event.workflow_run.path, '.github/workflows/matrix.yml')\n",
         "a run a person cancelled, or a pull request's workflow of the same name, starts it"),
    ):
        if needed not in text:
            problems += fail(f"repeat.yml: {why}")
    if not all(line in text for line in ("          RUN: ${{ github.event.workflow_run.id }}\n",
                                         "          ATTEMPT: ${{ github.event.workflow_run.run_attempt }}\n",
                                         'run: python3 .github/repeat.py "$RUN" "$ATTEMPT"\n')):
        problems += fail("repeat.yml does not hand over the run that ended")
    if text.count("uses:") != 1 or "head_sha" in text or "head_branch" in text:
        problems += fail("repeat.yml takes more than the default branch's code")
    limit = int(re.search(r"^    timeout-minutes: (\d+)$", text, re.M).group(1))
    if not repeat.WAIT_MINUTES + repeat.POLL_SECONDS / 60 < limit <= 360:
        problems += fail(f"repeat.yml's job ends at {limit} minutes, before its wait of {repeat.WAIT_MINUTES} does")
    return problems


# What branch protection requires on main; the run summary must never be one of them.
REQUIRED_CHECKS = (
    "unit and agent suites", "unit and agent suites on windows", "functional on Gradle 8.14",
    "functional on Gradle 9",
    "select on another machine", "select on windows, against a map captured on linux",
    "select on windows, against a map captured on windows", "select on linux, against a map captured on windows",
    "coverage gate", "guards, fast and the change's own", "guards, every one", "no private references",
    "no guard weakened",
)
# The workflows that end in one summary, and the jobs it need not wait for.
RUN_SUMMARIES = {"verify.yml": (), "guards.yml": (), "matrix.yml": ()}


def run_summary_problems(text, exempt=()):
    """What keeps a workflow's `run-summary` job from summing up every job, or makes it gate one."""
    block = _job_block(text, "run-summary")
    if block is None:
        return ["no run-summary job"]
    problems = []
    jobs = re.findall(r"^  ([\w-]+):\s*$", text.split("\njobs:\n", 1)[1], re.M)
    listed = re.search(r"^    needs: \[([^\]]*)\]", block, re.M)
    needs = {job.strip() for job in listed.group(1).split(",")} if listed else set()
    for job in jobs:
        if job != "run-summary" and job not in exempt and job not in needs:
            problems.append(f"run-summary does not wait for {job}")
    if not re.search(r"^    if: always\(\)", block, re.M):
        problems.append("run-summary does not run when a job failed (if: always())")
    name = re.search(r"^    name: (.+)$", block, re.M)
    if not name or name.group(1) in REQUIRED_CHECKS:
        problems.append(f"run-summary is named {name.group(1) if name else None!r}, a required check or none")
    if "python3 .github/run_summary.py" not in block or "NEEDS: ${{ toJSON(needs) }}" not in block:
        problems.append("run-summary does not hand the job results to .github/run_summary.py")
    return problems


def case_each_run_ends_in_one_summary_that_waits_for_every_job_and_gates_nothing():
    problems = 0
    for name, exempt in RUN_SUMMARIES.items():
        with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as handle:
            text = handle.read()
        for problem in run_summary_problems(text, exempt):
            problems += fail(f"{name}: {problem}")
        if f"run_summary.py .github/workflows/{name} " not in text:
            problems += fail(f"{name}: run-summary reads another workflow's jobs")
    return problems


def case_a_run_summary_that_misses_a_job_or_gates_is_reported():
    problems = 0
    with open(os.path.join(WORKFLOWS, "guards.yml"), encoding="utf-8") as handle:
        text = handle.read()
    for edited, expected in (
        (text.replace("needs: [changes, fast-shard, fast, full-shard, full]",
                      "needs: [changes, fast-shard, fast, full-shard]"), "does not wait for full"),
        (text.replace("    name: run summary\n", "    name: guards, every one\n"), "a required check"),
        (text.replace("    if: always() && needs.changes.outputs.code != 'false'\n    runs-on: ubuntu-24.04\n    steps:\n"
                      "      - uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1\n"
                      "      - uses: actions/download-artifact@9000827ccba6bdab643e8b6fd33ac0654aef8333 # v8.0.2\n"
                      "        with:\n          pattern: guards-*",
                      "    if: needs.changes.outputs.code != 'false'\n    runs-on: ubuntu-24.04\n    steps:\n"
                      "      - uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1\n"
                      "      - uses: actions/download-artifact@9000827ccba6bdab643e8b6fd33ac0654aef8333 # v8.0.2\n"
                      "        with:\n          pattern: guards-*"), "if: always()"),
    ):
        found = run_summary_problems(edited, RUN_SUMMARIES["guards.yml"])
        if edited == text:
            problems += fail(f"the fixture edit for {expected!r} no longer applies to guards.yml")
        elif not any(expected in problem for problem in found):
            problems += fail(f"an edited guards.yml was not reported for {expected!r}: {found}")
    return problems


def case_a_captured_jdk_is_named_as_temurin_publishes_the_same_build():
    """setup-java refuses a version with a build number unless it equals a published name, and a
    map selected against on another build runs every test."""
    published = [("21.0.13+100000002.0.LTS", "21.0.13.1+2-LTS"), ("21.0.13+9.0.LTS", "21.0.13+9-LTS")]
    problems = 0
    for installed, runtime, expected in (
            ("21.0.13+9", "21.0.13+9-LTS", "21.0.13+9.0.LTS"),
            ("21.0.13+9.0", None, "21.0.13+9.0.LTS"),
            ("21.0.13+2", "21.0.13.1+2-LTS", "21.0.13+100000002.0.LTS"),
            ("21.0.13+9.0.LTS", None, "21.0.13+9.0.LTS"),
            ("21.0.13+90", None, "21.0.13+90"),
            ("21.0.13+2", None, "21.0.13+2")):
        if (got := ci.temurin_version(installed, runtime, published)) != expected:
            problems += fail(f"{installed} ({runtime}) is named {got}, not {expected}")
    if (got := ci.temurin_version("21.0.13+9.0", None, [])) != "21.0.13+9":
        problems += fail(f"with nothing published, 21.0.13+9.0 is named {got}")
    return problems


def case_codeql_drops_only_the_excluded_rule_on_its_one_file():
    """The exclusion must not hide the same rule on another workflow, or another rule on the matrix."""
    rule, path = ci.CODEQL_EXCLUDED

    def result(rule_id, uri):
        return {"ruleId": rule_id, "locations": [{"physicalLocation": {"artifactLocation": {"uri": uri}}}]}

    results = [result(rule, path), result(rule, ".github/workflows/verify.yml"),
               result("actions/code-injection/critical", path)]
    with tempfile.TemporaryDirectory() as tmp:
        sarif = os.path.join(tmp, "actions.sarif")
        with open(sarif, "w", encoding="utf-8") as handle:
            json.dump({"runs": [{"results": results}]}, handle)
        removed = ci.codeql_exclude(sarif)
        with open(sarif, encoding="utf-8") as handle:
            kept = json.load(handle)["runs"][0]["results"]
    if removed != 1 or kept != results[1:]:
        return fail(f"codeql-exclude removed {removed} and kept {kept}")
    return 0


def case_a_warning_fails_the_run_unless_it_is_recorded():
    recorded = run_warnings.recorded_warnings(
        "# comment\nselect on * | Node.js 20 actions are deprecated* | the action has no release on Node 24\n")
    problems = 0
    for warnings, expected in (
        ([], []),
        ([("select on windows", "Node.js 20 actions are deprecated.\nThe following actions...")], []),
        ([("build", "Node.js 20 actions are deprecated. x")],
         [("build", "Node.js 20 actions are deprecated. x")]),
        ([("select on linux", "No files were found with the provided path: x")],
         [("select on linux", "No files were found with the provided path: x")]),
    ):
        found = run_warnings.unrecorded(warnings, recorded)
        if found != expected:
            problems += fail(f"{warnings}: expected {expected}, got {found}")
    return problems


def case_the_run_s_warnings_are_read_from_its_finished_jobs():
    """Only a finished job's warnings count; a notice or the summary's own running job do not."""
    pages = {
        "repos/o/r/actions/runs/1/jobs?filter=latest&per_page=100": [
            {"id": 1, "name": "build", "status": "completed"}, {"id": 2, "name": ci.RUN_SUMMARY, "status": "in_progress"}],
        "repos/o/r/check-runs/1/annotations?per_page=100": [
            {"annotation_level": "warning", "message": "Node.js 20 actions are deprecated."},
            {"annotation_level": "notice", "message": "runner image moves"}],
        "repos/o/r/check-runs/2/annotations?per_page=100": [{"annotation_level": "warning", "message": "own step"}],
    }
    problems = 0
    real_gh, real_recorded = run_warnings._gh, run_warnings.RECORDED
    try:
        run_warnings._gh = pages.__getitem__
        with tempfile.TemporaryDirectory() as root:
            for recorded, expected in (("", 1), ("build | Node.js 20 actions are deprecated* | no release yet\n", 0)):
                run_warnings.RECORDED = os.path.join(root, "recorded.txt")
                with open(run_warnings.RECORDED, "w", encoding="utf-8") as handle:
                    handle.write(recorded)
                out = io.StringIO()
                with contextlib.redirect_stdout(out):
                    code = run_warnings.main(["o/r", "1"])
                if code != expected or "1 warning(s)" not in out.getvalue():
                    problems += fail(f"recorded {recorded!r}: exit {code}, printed {out.getvalue()!r}")
    finally:
        run_warnings._gh, run_warnings.RECORDED = real_gh, real_recorded
    with open(os.path.join(WORKFLOWS, "verify.yml"), encoding="utf-8") as handle:
        if f"    name: {ci.RUN_SUMMARY}\n" not in (_job_block(handle.read(), "run-summary") or ""):
            problems += fail("verify.yml's run-summary job is not named as push reuse expects")
    return problems


def case_every_recorded_warning_has_a_reason():
    with open(run_warnings.RECORDED, encoding="utf-8") as handle:
        run_warnings.recorded_warnings(handle.read())
    try:
        run_warnings.recorded_warnings("build | some warning\n")
    except SystemExit:
        return 0
    return fail("a recorded warning without a reason was accepted")


def same_build_problems(workflow, verify, projects):
    """Why the same-build check would leave a project out, or a pull request its three."""
    problems = []
    listed = re.findall(r"- \{ project: ([\w-]+), version: '([^']+)' \}", _job_block(workflow, "project") or "")
    wanted = [(name, version) for name, project in projects.items() for version in project["versions"]]
    if sorted(listed) != sorted(wanted):
        problems.append(f"same-build.yml runs {sorted(set(listed) ^ set(wanted))} or not, unlike the projects on disk")
    summary = _job_block(workflow, "summary") or ""
    if "needs: [plugins, project, known]" not in summary or "    if: always()\n" not in summary \
            or "same_build.py --judge results" not in summary or "contains(needs.*.result, 'failure')" not in summary:
        problems.append("same-build.yml's last job does not judge every other one")
    if "--expect fixtures/same-build/known-0.11.0.txt" not in (_job_block(workflow, "known") or ""):
        problems.append("same-build.yml no longer proves that the check can fail")
    if "same_build.py --tier pull-request" not in (_job_block(verify, "same-build") or ""):
        problems.append("verify.yml does not run the pull request's projects")
    short = sorted(name for name, project in projects.items() if project.get("pull-request"))
    if short != ["android-on-jvm", "jar-rewriting", "maven-reactor"]:
        problems.append(f"a pull request builds {short}")
    return problems


def case_the_same_build_check_runs_every_project():
    projects = same_build.load_projects()
    texts = {}
    for name in ("same-build.yml", "verify.yml"):
        with open(os.path.join(WORKFLOWS, name), encoding="utf-8") as handle:
            texts[name] = handle.read()
    workflow, verify = texts["same-build.yml"], texts["verify.yml"]
    problems = sum(fail(problem) for problem in same_build_problems(workflow, verify, projects))
    for edited, other, on_disk, expected in (
        (workflow.replace("          - { project: jar-rewriting, version: '9.8.0' }\n", ""), verify, projects, "unlike the projects"),
        (workflow, verify, {**projects, "new": {"versions": {"8.14": {}}}}, "unlike the projects"),
        (workflow.replace("needs: [plugins, project, known]", "needs: [plugins, project]"), verify, projects, "does not judge"),
        (workflow.replace("            --expect fixtures/same-build/known-0.11.0.txt", "           "), verify, projects, "can fail"),
        (workflow, verify.replace("--tier pull-request", "--tier full"), projects, "verify.yml does not run"),
        (workflow, verify, {name: {**project, "pull-request": None} for name, project in projects.items()}, "a pull request builds []"),
    ):
        if not any(expected in problem for problem in same_build_problems(edited, other, on_disk)):
            problems += fail(f"an edited same-build check was not reported for {expected!r}")
    return problems


CASES = (
    case_the_same_build_check_runs_every_project,
    case_a_captured_jdk_is_named_as_temurin_publishes_the_same_build,
    case_every_functional_shard_keeps_its_evidence_when_it_fails,
    case_a_shard_that_drops_its_evidence_is_reported,
    case_the_windows_functional_suites_run_in_the_release_check_only,
    case_the_test_kit_listing_names_each_cached_file_and_its_size,
    case_no_test_kit_home_is_said_rather_than_silent,
    case_a_tooling_api_home_is_listed_too,
    case_the_gradle_seed_resolves_each_listed_module_but_not_the_fixtures_own,
    case_the_gradle_seed_resolves_again_what_it_already_holds,
    case_the_gradle_seed_asks_the_fixtures_repositories_in_their_order,
    case_the_seed_size_counts_metadata_and_files,
    case_every_job_running_the_gradle_suite_reads_the_seed,
    case_a_gradle_suite_job_without_the_seed_is_reported,
    case_a_dropped_or_rate_limited_download_is_a_download_failure,
    case_the_matrix_builds_through_the_download_rerun,
    case_every_corpus_job_starts_from_the_dependency_pack,
    case_a_failure_that_is_not_a_download_is_not_rerun,
    case_a_build_that_failed_on_a_download_runs_once_more,
    case_the_release_s_download_waits_out_a_repository_that_refuses_for_now,
    case_the_release_s_download_fails_at_once_on_any_other_error,
    case_the_release_s_download_covers_the_modules_a_job_names,
    case_a_download_that_fails_with_the_mirror_asks_central_at_once,
    case_a_wrong_checksum_is_asked_for_nowhere_else_and_names_the_command,
    case_the_release_asks_the_mirror_then_downloads_then_builds,
    case_every_build_of_this_repository_checks_what_it_resolves,
    case_a_version_without_a_checksum_is_named_with_the_command,
    case_a_file_is_pinned_only_when_the_repositories_agree,
    case_pinning_keeps_what_was_pinned_and_refuses_other_bytes,
    case_a_repository_s_answer_is_its_own_bytes_or_none,
    case_a_refused_pin_leaves_the_file_as_it_was,
    case_on_windows_the_wrapper_script_runs_as_its_batch_file,
    case_output_the_console_cannot_encode_passes_through_untouched,
    case_the_unit_job_names_the_command_for_a_missing_checksum,
    case_the_matrix_tests_only_the_candidate_a_dispatch_names,
    case_only_every_guard_runs_on_a_schedule_once_a_day,
    case_code_scanning_runs_on_main_never_on_pull_requests,
    case_the_coverage_badge_states_the_gates_minimums,
    case_a_badge_one_point_off_either_gate_is_reported,
    case_a_code_file_moved_into_docs_still_needs_the_checks,
    case_a_line_added_under_a_released_version_fails_naming_it,
    case_a_release_entry_passes,
    case_a_line_added_under_unreleased_fails_pointing_at_the_fragments,
    case_a_patch_section_taking_an_earlier_unreleased_section_passes,
    case_a_release_commit_made_by_the_join_passes,
    case_a_patch_section_passes,
    case_a_redated_release_fails,
    case_a_release_renamed_to_a_new_version_fails,
    case_a_line_under_a_released_version_fails_whatever_breaks_lines_above_it,
    case_the_changelog_check_reads_the_root_changelog_from_a_subdirectory,
    case_preamble_link_and_blank_lines_pass,
    case_a_changelog_git_cannot_read_fails_the_check,
    case_the_changelog_check_runs_on_every_pull_request_and_push_to_main,
    case_a_changelog_workflow_that_skips_or_stops_checking_is_reported,
    case_a_squash_onto_a_moved_main_that_undoes_its_change_fails,
    case_a_release_may_wrap_an_entry_again_and_is_warned_of_one_it_rewrote,
    case_an_entry_lost_beside_an_older_release_is_no_release,
    case_a_release_that_drops_a_commit_with_its_fragment_fails_on_both,
    case_a_deletion_or_an_older_state_outside_the_window_passes,
    case_a_reverts_check_git_cannot_read_fails_the_check,
    case_a_fragment_in_the_changelogs_own_shape_passes,
    case_a_fragment_that_would_not_join_as_written_fails,
    case_the_changelog_check_reads_each_fragment_a_change_adds_or_edits,
    case_fragments_join_as_if_each_pull_request_had_added_its_lines_by_hand,
    case_the_join_deletes_the_fragments_it_joined_and_refuses_an_invalid_one,
    case_two_pull_requests_adding_fragments_merge_without_conflict,
    case_only_a_docs_change_skips_the_checks,
    case_a_change_to_product_sources_is_known_as_one,
    case_every_pull_request_workflow_cancels_its_superseded_run,
    case_a_change_runs_the_verify_jobs_its_paths_can_affect,
    case_verify_runs_each_job_on_the_answer_its_suites_need,
    case_a_push_to_main_skips_only_what_its_pull_request_run_proved,
    case_only_the_jobs_that_read_an_answer_prove_it,
    case_a_test_that_can_skip_is_listed_before_the_matrix_refuses_it,
    case_reuse_on_push_prints_what_decide_reads,
    case_a_push_of_documents_runs_only_their_tests_when_main_was_proved,
    case_the_tests_that_read_a_document_run_whole,
    case_every_verify_job_has_a_time_limit,
    case_a_sweep_names_the_pull_requests_it_makes_wait,
    case_a_plan_step_with_no_pull_request_open_ends_green,
    case_a_change_no_suite_reads_narrows_the_pull_requests_guards,
    case_the_guard_workflows_are_read_only_and_cover_every_pull_request,
    case_every_verify_job_waits_for_the_change_and_runs_unless_told_not_to,
    case_the_source_scan_finds_the_test_classes_and_only_them,
    case_shards_that_partition_the_suite_pass,
    case_every_way_a_test_class_can_go_untested_fails,
    case_every_sharded_suite_runs_all_its_shards,
    case_a_shard_accepts_only_its_own_classes,
    case_a_shard_job_fails_when_its_check_does,
    case_the_shards_checks_cover_every_class_once,
    case_no_downloaded_shard_is_every_shard_missing,
    case_the_table_puts_each_class_in_one_shard_longest_first,
    case_the_table_takes_the_mean_of_each_class_over_the_runs_that_have_it,
    case_the_table_reads_each_matrix_cell_of_its_system_and_task,
    case_a_test_class_with_no_shard_table_entry_is_named_with_the_entry_to_add,
    case_the_table_command_reports_what_no_run_measured,
    case_a_shard_table_change_names_the_modules_whose_entries_moved,
    case_every_functional_test_class_has_a_shard_table_entry,
    case_a_table_the_filters_cannot_use_is_reported,
    case_the_committed_table_is_usable_and_names_only_suites_the_workflow_shards,
    case_the_maven_source_scan_leaves_out_its_break_attempts,
    case_guard_shards_that_partition_the_selection_and_fire_pass,
    case_every_way_a_selected_guard_can_go_unproved_fails,
    case_every_guard_job_runs_all_its_shards_under_its_required_name,
    case_a_dispatch_runs_only_its_named_shards_while_nothing_deciding_the_others_changed,
    case_an_earlier_run_stands_in_only_for_shards_it_proved_at_a_commit_still_alike,
    case_only_the_job_that_reads_another_run_reads_actions_and_every_shard_names_its_run,
    case_every_guard_shard_retries_its_results_upload,
    case_each_guard_check_reports_its_shards_and_the_every_guard_one_keeps_their_costs,
    case_guard_results_with_timings_read_as_those_without,
    case_finds_a_map_under_a_task_directory_it_could_not_predict,
    case_find_map_prints_a_readable_file_because_the_workflow_greps_it,
    case_no_map_is_reported_rather_than_returned_as_success,
    case_the_newest_map_wins_when_a_project_has_several,
    case_the_mutation_changes_exactly_its_line,
    case_a_mutation_that_would_be_silent_fails_loudly,
    case_restore_is_the_mutation_backwards,
    case_each_source_gets_its_own_mutation_and_restore,
    case_a_source_without_a_mutation_is_refused,
    case_the_epsilon_round_fails_unless_the_registry_test_ran_by_its_load,
    case_a_map_from_another_os_must_widen_the_run_and_say_why,
    case_discard_removes_results_and_leaves_the_map_alone_by_default,
    case_discard_on_a_clean_tree_is_not_an_error,
    case_a_tag_pin_is_reported,
    case_a_sha_without_its_version_comment_is_reported,
    case_every_workflow_pins_its_actions_by_sha,
    case_no_workflow_names_a_moving_linux_runner,
    case_an_upload_without_a_retention_or_a_reader_is_reported,
    case_every_upload_names_its_retention_and_its_reader,
    case_a_map_consumer_that_resolves_its_own_jdk_is_reported,
    case_every_map_consumer_runs_its_capture_jdk,
    case_every_workflow_keeps_the_gradle_notice_off_and_saves_no_cache_under_a_daemon,
    case_a_workflow_without_the_switch_or_a_writing_job_without_the_stop_is_reported,
    case_every_job_running_the_maven_suite_restores_its_distributions,
    case_every_job_running_the_maven_suite_reads_a_seed,
    case_the_guard_jobs_read_the_seed_of_every_maven_shard,
    case_a_maven_suite_job_without_a_seed_is_reported,
    case_verify_reuses_compiled_outputs_but_not_the_samples,
    case_a_build_without_the_cache_or_a_sample_with_it_is_reported,
    case_a_seed_takes_what_a_build_downloaded_but_not_the_plugin_or_failures,
    case_a_maven_suite_job_without_the_distribution_cache_is_reported,
    case_the_reference_table_and_the_matrix_cells_agree,
    case_a_table_that_drifts_from_the_cells_is_reported,
    case_a_malformed_row_or_axis_is_reported,
    case_a_cells_file_that_cannot_be_read_or_lies_about_its_os_stops_the_check,
    case_the_two_runs_together_expand_to_every_cell_shard_once,
    case_a_complete_run_is_green,
    case_a_cell_missing_a_test_the_reference_ran_fails_naming_it,
    case_a_cell_run_in_shards_counts_as_one,
    case_a_test_class_no_shard_ran_is_reported,
    case_a_cell_s_shard_runs_and_uploads_as_its_own,
    case_the_verdict_over_both_runs_is_red_for_anything_absent_or_not_green,
    case_a_run_s_own_check_wants_its_unit_job_its_classes_and_its_reference_cell,
    case_the_verdict_reads_the_cells_table_and_classes_of_the_candidate,
    case_the_matrix_workflow_hands_each_list_to_its_job,
    case_the_verdict_s_names_are_the_workflow_s,
    case_the_candidate_s_own_sources_say_which_classes_must_run,
    case_a_skip_passes_only_where_the_allowlist_names_it,
    case_a_cell_with_no_tests_fails,
    case_a_cell_that_ran_the_defaults_under_another_label_fails,
    case_a_row_whose_proving_test_ran_nowhere_fails,
    case_a_row_whose_proving_test_was_skipped_fails_even_where_the_skip_is_allowed,
    case_a_failed_test_or_missing_identity_fails_the_cell,
    case_a_missing_or_wider_cell_fails,
    case_a_job_that_ran_another_commit_fails,
    case_a_cell_with_two_tasks_results_fails,
    case_the_early_access_job_is_dispatched_bounded_and_read_only,
    case_the_early_access_check_passes_only_when_its_test_passed,
    case_the_early_access_check_warns_on_a_wider_run_and_still_passes,
    case_the_release_ships_the_tested_bytes_and_keeps_each_key_on_its_job,
    case_a_release_that_rebuilds_or_spreads_a_key_is_reported,
    case_a_rehearsal_that_attests_files_a_suite_did_not_pass_on_is_reported,
    case_the_rehearsal_runs_the_shards_verify_runs,
    case_a_suite_job_accepts_only_the_listed_files,
    case_no_job_takes_files_that_verify_did_not_list,
    case_a_release_that_ships_files_verify_did_not_list_is_reported,
    case_a_tag_releases_its_version_and_a_dispatch_rehearses,
    case_a_rehearsal_runs_only_on_a_release_lines_candidate,
    case_the_changelog_check_finds_exactly_the_section_it_is_given,
    case_a_tag_refuses_a_fragment_left_unjoined,
    case_security_names_the_release_key,
    case_a_tag_skips_its_tests_only_when_one_green_rehearsal_tested_the_same_code,
    case_a_reuse_rule_left_out_lets_a_tag_skip_its_tests,
    case_the_doc_tests_cover_every_doc_a_test_reads,
    case_the_release_record_names_the_run_that_tested_its_files,
    case_a_release_collects_only_its_own_versions_files,
    case_an_upload_job_re_run_after_its_registry_published_ends_green_before_signing,
    case_a_sweep_of_every_project_can_be_asked_for,
    case_a_sweep_without_inputs_runs_the_full_arm_of_every_project,
    case_a_record_job_archives_the_checkout_the_plan_names,
    case_a_record_job_ends_green_only_for_a_project_broken_without_yoriwake_too,
    case_a_failed_project_is_declared_missing_and_the_rest_still_merge,
    case_an_arm_that_measured_nothing_makes_the_sweep_partial_and_red_after_its_release,
    case_a_clean_build_only_yoriwake_breaks_turns_the_sweep_red_and_a_broken_project_does_not,
    case_each_project_s_slices_follow_its_own_record_and_the_merge_follows_them_all,
    case_a_record_job_hands_its_slices_the_last_full_sweeps_whether_or_not_they_hold_it,
    case_the_ordered_runs_are_off_unless_asked_and_reach_the_slices_and_the_merge,
    case_a_record_job_leaves_no_untracked_file_in_the_checkout_its_isolated_recording_builds,
    case_an_isolated_recording_that_fails_is_not_reported_as_one_out_of_time,
    case_every_arm_of_a_sweep_project_says_how_it_ended,
    case_no_log_s_last_line_read_as_a_cause_can_be_a_progress_line,
    case_each_long_test_suite_prints_progress_and_no_guest_build_sees_it,
    case_a_suite_step_starts_with_its_suite,
    case_a_failed_record_names_each_arm_it_leaves_unmeasured,
    case_a_budget_recording_that_picked_nothing_is_skipped_by_design_once,
    case_a_completion_keeps_this_run_s_files_of_a_project_it_redid,
    case_a_budget_slice_says_an_empty_pick_by_design_and_names_a_slice_of_no_paired_rows,
    case_a_sweep_is_planned_from_the_last_full_sweeps_and_without_them,
    case_a_completion_that_cannot_complete_is_refused_before_it_measures,
    case_the_narrow_tier_plans_the_line_only_arm_alone,
    case_a_change_to_the_maven_plugin_alone_sweeps_the_maven_projects,
    case_a_completion_publishes_both_runs_from_the_earlier_runs_newest_draft,
    case_a_completion_of_a_run_with_no_draft_is_refused_and_publishes_nothing,
    case_the_doctor_is_asked_after_the_record_s_upload_and_never_decides_the_sweep,
    case_each_release_asset_of_a_sweep_stays_under_github_s_limit,
    case_a_re_run_merge_uploads_its_tarball_to_the_draft_it_created,
    case_the_merge_runs_both_replays_over_the_shared_recordings_whatever_they_find,
    case_the_release_says_when_the_optimistic_replay_could_not_decide_rows,
    case_a_re_run_merge_leaves_one_draft_for_its_tag_once_its_tarball_is_up,
    case_the_replay_reads_a_sweep_s_evidence_from_its_tarball_or_its_parts,
    case_a_missing_or_short_evidence_part_fails_its_reader_before_it_extracts,
    case_the_machine_sampler_logs_memory_disk_and_the_largest_processes,
    case_every_measuring_step_samples_the_machine_until_it_ends,
    case_no_guest_build_writes_to_the_run_page,
    case_real_commits_are_replayed_in_a_job_of_their_own_that_no_slice_waits_for,
    case_a_full_run_measures_each_row_against_an_isolated_map_too_and_loses_no_row_to_it,
    case_the_merge_downloads_what_it_merges_and_not_the_dependencies,
    case_a_link_planted_in_an_artifact_never_reaches_what_the_merge_publishes,
    case_a_sweep_project_s_slices_and_replay_install_the_record_job_s_jdk_builds,
    case_the_merge_writes_the_page_and_uploads_the_results_whenever_it_merged,
    case_every_setup_gradle_step_writes_its_summary_only_when_it_can_explain_a_failure,
    case_a_setup_gradle_step_that_writes_its_summary_on_success_is_reported,
    case_a_green_run_summarises_every_job_and_each_suites_shards,
    case_a_failed_run_names_the_job_the_test_and_the_shard_that_left_nothing,
    case_a_run_that_kept_shards_names_the_run_each_came_from,
    case_a_guard_that_did_not_fire_is_counted_and_listed,
    case_failure_detail_stops_at_twenty_lines_and_counts_the_rest,
    case_an_unreadable_file_is_a_line_not_an_exit_code,
    case_skipped_and_cancelled_jobs_and_no_results_are_said_as_such,
    case_a_push_to_main_names_the_run_it_reused_or_why_none,
    case_what_passed_only_on_a_repeat_is_named,
    case_a_results_file_cut_short_is_read_as_such,
    case_a_repeat_s_finding_warns_in_the_matrix_and_is_a_line_in_verify,
    case_each_results_artifact_is_found_by_its_job_s_name,
    case_only_a_run_with_a_job_no_runner_took_is_repeated,
    case_a_repeat_waits_for_its_run_and_asks_again,
    case_the_repeat_workflow_runs_the_default_branch_s_code_for_the_matrix_alone,
    case_each_run_ends_in_one_summary_that_waits_for_every_job_and_gates_nothing,
    case_a_run_summary_that_misses_a_job_or_gates_is_reported,
    case_every_job_that_measures_restores_the_one_published_plugin,
    case_a_failed_history_preflight_takes_no_shard_out,
    case_a_history_run_compares_with_the_run_it_names_and_stands_without_it,
    case_every_job_with_a_jdk_asks_central_s_mirror,
    case_the_mirror_step_installs_for_gradle_and_maven_or_nothing,
    case_the_init_script_and_the_harnesses_agree_with_the_mirror_step,
    case_a_failed_shard_uploads_its_compile_gate_probe_log,
    case_the_publish_jobs_restore_the_cache_of_the_job_that_publishes_on_main,
    case_codeql_drops_only_the_excluded_rule_on_its_one_file,
    case_a_warning_fails_the_run_unless_it_is_recorded,
    case_the_run_s_warnings_are_read_from_its_finished_jobs,
    case_every_recorded_warning_has_a_reason,
    # Last: it judges what the others opened.
    case_the_cases_that_read_a_document_are_listed,
)


def case_every_case_in_this_file_is_registered():
    """Six cases were once defined and never run. The guard is cheap; the silence was not."""
    defined = {
        name
        for name, value in globals().items()
        if name.startswith("case_") and callable(value) and name != "case_every_case_in_this_file_is_registered"
    }
    registered = {case.__name__ for case in CASES}
    missing = sorted(defined - registered)
    return fail(f"defined but not in CASES: {missing}") if missing else 0


def main(argv=None):
    """Every case, or only those named on the command line (release.yml runs the ones that read docs)."""
    names = sys.argv[1:] if argv is None else argv
    every = CASES + (case_every_case_in_this_file_is_registered,)
    unknown = [name for name in names if name not in {case.__name__ for case in every}]
    if unknown:
        print(f"no such case: {unknown}")
        return 1
    chosen = tuple(case for case in every if case.__name__ in names) if names else every
    problems = 0
    WHOLE[0] = not names
    watch_documents()
    for case in chosen:
        print(case.__name__)
        RUNNING[0] = case.__name__
        try:
            problems += case()
        finally:
            RUNNING[0] = None
        RAN.add(case.__name__)
    if problems:
        print(f"\n{problems} failed check(s)")
        return 1
    print(f"\n{len(chosen)} cases, all green")
    return 0


def test_ci():
    assert main([]) == 0


if __name__ == "__main__":
    sys.exit(main())
