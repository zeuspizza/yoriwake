"""
Tests for `same_build.py`: what counts as a difference, what the list may allow, and what is left out
of the comparison. No build runs here.

Run: `python scripts/test_same_build.py`
"""

import contextlib
import copy
import io
import json
import os
import sys
import tempfile
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import same_build as sb  # noqa: E402

# load() writes it over three lines, on the second page.
SENTENCE = "the task `yoriwakeDecodeTest`\nruns after the tests"


def fail(message):
    print(f"  FAIL: {message}")
    return 1


def refused(call, expected, what):
    """One failure unless `call` raises a CheckError that says `expected`."""
    try:
        call()
    except sb.CheckError as error:
        return 0 if expected in str(error) else fail(f"{what}: refused with {error}")
    return fail(f"{what}: accepted")


def seen(**changes):
    """An observed build that passed; `changes` replace whole kinds."""
    build = {
        "exit": {"build": "passes"}, "failure": {"cause": "none"},
        "task": {":app:test": "executed", ":app:jar": "UP-TO-DATE"},
        "test": {"app/build/test-results/test app.ATest.one()": "passed"},
        "report": {"app/build/reports/r.xml app/A class LINE": "3 of 4"},
        "output": {"app/build/libs/app.jar": "abc", "app/build/reports/r.xml": "a report"}, "console": {}, "git": {}, "configuration-cache": {"entry": "stored"},
        "left-behind": {".gradle": "there"},
    }
    return {**build, **changes}


def entry(**changes):
    return {"kind": "task", "names": [":app:yoriwakeDecodeTest"], "without": "absent", "with": "executed",
            "projects": ["one"], "modes": ["recording"], "builds": ["S1"], "reference": SENTENCE, **changes}


def projects(root, **changes):
    """A project directory with one project, `one`, of one Gradle version."""
    os.makedirs(os.path.join(root, "one"))
    text = {"reason": '"why"', "pull-request": '"8.14"', "tool": '"gradle"', "command": '["test"]', **changes}
    with open(os.path.join(root, "one", "project.toml"), "w", encoding="utf-8") as handle:
        handle.write("".join(f"{key} = {value}\n" for key, value in text.items() if value))
        handle.write('[versions."8.14"]\n')
        for which in ("module", "sibling") if changes.get("sibling", True) else ("module",):
            handle.write(f'[breaks.{which}]\nfile = "f"\nold = "a"\nnew = "b"\ntest = "app.{which}.t()"\n')
    return sb.load_projects(root)


def load(entries, known=None):
    """The list as `load_differs` reads it from a file of `entries`."""
    with tempfile.TemporaryDirectory() as root:
        known = known or projects(os.path.join(root, "projects"))
        with open(os.path.join(root, "differs.toml"), "w", encoding="utf-8") as handle:
            for each in entries:
                handle.write("[[differs]]\n" + "".join(f"{key} = {json.dumps(value)}\n" for key, value in each.items()))
        with open(os.path.join(root, "reference.md"), "w", encoding="utf-8") as handle:
            handle.write("Nothing of it.\n")
        with open(os.path.join(root, "commands.md"), "w", encoding="utf-8") as handle:
            handle.write("Text. Then the task\n`yoriwakeDecodeTest` runs after\nthe tests. More.\n")
        pages = [os.path.join(root, name) for name in ("reference.md", "commands.md")]
        return sb.load_differs(os.path.join(root, "differs.toml"), pages, known)


def case_two_equal_builds_have_no_difference():
    found = sb.compare(seen(), seen())
    return fail(f"equal builds differ: {found}") if found else 0


def case_a_difference_of_each_kind_is_reported():
    problems = 0
    for kind, value in (
        ("failure", {"cause": "other"}),
        ("task", {":app:test": "UP-TO-DATE", ":app:jar": "UP-TO-DATE"}),
        ("task", {":app:test": "executed"}),
        ("test", {}),
        ("report", {"app/build/reports/r.xml app/A class LINE": "2 of 4"}),
        ("output", {"app/build/libs/app.jar": "abd", "app/build/reports/r.xml": "a report"}),
        ("console", {"Deprecated": "printed"}),
        ("git", {"new.txt": "??"}),
        ("configuration-cache", {"entry": "reused"}),
        ("left-behind", {".gradle": "there", ".yoriwake": "there"}),
    ):
        found = sb.compare(seen(), seen(**{kind: value}))
        if [difference["kind"] for difference in found] != [kind]:
            problems += fail(f"a changed {kind} gave {found}")
    return problems


def case_a_build_that_ends_otherwise_is_told_by_its_end_and_its_cause():
    failing = seen(exit={"build": "fails"}, failure={"cause": "Failed to transform lib.jar"}, output={}, test={})
    kinds = [difference["kind"] for difference in sb.compare(seen(), failing)]
    back = [difference["kind"] for difference in sb.compare(failing, seen())]
    return 0 if kinds == back == ["exit", "failure"] else fail(f"told as {kinds} and {back}")


def case_two_failing_builds_are_compared_whole():
    one = seen(exit={"build": "fails"})
    two = seen(exit={"build": "fails"}, test={})
    two["task"] = {":app:test": "executed"}
    kinds = [difference["kind"] for difference in sb.compare(one, two)]
    return 0 if kinds == ["task", "test"] else fail(f"told as {kinds}")


def case_a_selecting_build_must_fail_what_the_unmodified_one_fails():
    name = "app/build/test-results/test app.ATest.one()"
    broken = seen(test={name: "failed: E: no", "other": "passed"})
    problems = 0
    for ran, lost in (({name: "failed: E: no"}, []), ({name: "passed"}, [name]), ({}, [name])):
        if sb.lost_tests(broken, seen(test=ran)) != lost:
            problems += fail(f"with {ran}, lost {sb.lost_tests(broken, seen(test=ran))}")
    return problems


ONE = {"one": {"tool": "gradle", "versions": {"8.14": {}, "9.8.0": {}}}, "two": {"tool": "maven", "versions": {"3.9.16": {}}}}
HERE = ("one", "8.14", "off", "recording", "S1")


def case_the_list_allows_exactly_what_an_entry_names():
    entries = load([entry()])
    difference = {"kind": "task", "name": ":app:yoriwakeDecodeTest", "without": "absent", "with": "executed"}
    problems = 0
    for where in (HERE, ("one", "9.8.0", "on", "recording", "S1")):
        if sb.listed_by(entries, ONE, where, difference) != 0:
            problems += fail(f"a listed difference is not allowed at {where}")
    for where, changed in (
        (("two", "3.9.16", "off", "recording", "S1"), {}), (("one", "8.14", "off", "selecting", "S1"), {}),
        (("one", "8.14", "off", "recording", "S2"), {}),
        (HERE, {"name": ":app:yoriwakeDecodeTest2"}), (HERE, {"with": "FAILED"}), (HERE, {"without": "executed"}),
        (HERE, {"kind": "output"}),
    ):
        if sb.listed_by(entries, ONE, where, {**difference, **changed}) is not None:
            problems += fail(f"the entry also allows {where} {changed}")
    for only, other in (({"versions": ["8.14"]}, ("one", "9.8.0", "off", "recording", "S1")),
                        ({"caches": ["off"]}, ("one", "8.14", "on", "recording", "S1"))):
        if sb.listed_by([entry(**only)], ONE, HERE, difference) != 0 or sb.listed_by([entry(**only)], ONE, other, difference) is not None:
            problems += fail(f"an entry for {only} alone does not hold there alone")
    return problems


def case_an_entry_must_be_needed_by_every_build_it_stands_for():
    """Judged value by value, an entry for two names in two modes would pass with each name in one."""
    entries = [entry(names=["a", "b"], modes=["recording", "selecting"], versions=["8.14"], caches=["off"])]
    every = [{"entry": 0, "name": name, "place": ["one", "8.14", "off", mode, "S1"]}
             for name in ("a", "b") for mode in ("recording", "selecting")]
    problems = 0
    for uses, expected in ((every, 0), (every[1:], 1), ([every[0], every[3]], 2), ([], 2)):
        if len(sb.unused(entries, ONE, uses)) != expected:
            problems += fail(f"used by {uses}: {sb.unused(entries, ONE, uses)}")
    both = sb.unused([*entries, entry(names=["a", "b"], modes=["selecting"], versions=["8.14"], caches=["off"])], ONE, every)
    if len(both) != 2 or any("entry 2" not in problem for problem in both):
        problems += fail(f"another entry's use counts: {both}")
    if len(sb.places(entry(projects=["one", "two"]), ONE)) != 5:
        problems += fail("an entry without versions does not stand for both of one project and, on Maven, no cache")
    return problems


def case_a_wrong_entry_is_refused():
    problems = 0
    for changed, expected in (
        ({"reference": "the task runs before the tests"}, "the reference does not say"),
        ({"reference": " "}, "the reference does not say"),
        ({"reference": "runs after the tests"}, "the reference does not say"),
        ({"versions": ["7.0"]}, "unknown versions"),
        ({"caches": ["perhaps"]}, "unknown caches"),
        ({"versions": []}, "a list of names"),
        ({"names": [":app:yoriwake*"]}, "a pattern"),
        ({"names": [":app:yoriwakeDecodeTes?"]}, "a pattern"),
        ({"names": []}, "a list of names"),
        ({"names": [1]}, "a list of names"),
        ({"kind": "anything"}, "no such kind"),
        ({"projects": ["two"]}, "unknown projects"),
        ({"modes": ["all"]}, "unknown modes"),
        ({"builds": ["S3"]}, "unknown builds"),
        ({"why": "because"}, "unknown keys"),
    ):
        problems += refused(lambda changed=changed: load([entry(**changed)]), expected, str(changed))
    return problems


def _result(root, name, entries, rows, complete=True, jobs=(("one", "8.14"),)):
    os.makedirs(os.path.join(root, name))
    with open(os.path.join(root, name, "result.json"), "w", encoding="utf-8") as handle:
        json.dump({"complete": complete, "jobs": jobs, "entries": entries, "rows": rows}, handle)


def _row(uses=(), differences=()):
    return {"project": "one", "version": "8.14", "cache": "off", "mode": "recording", "build": "S1",
            "listed": [{"entry": 0, "name": name, "place": ["one", "8.14", cache, "recording", "S1"]}
                       for name in uses for cache in ("off", "on")],
            "differences": list(differences)}


def case_a_full_run_is_judged_over_all_its_jobs():
    entries = [entry(names=["a", "b"])]
    difference = {"kind": "task", "name": "t", "without": "executed", "with": "FAILED"}
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        known = projects(os.path.join(root, "projects"))
        for name, results, expected in (
            ("used", [([_row(["a"])], {}), ([_row(["b"])], {})], []),
            ("idle", [([_row(["a"])], {})], ["(task, b): 2 of the builds"]),
            ("never", [([_row()], {})], ["(task, a): 2 of the builds", "(task, b): 2 of the builds"]),
            ("different", [([_row(["a", "b"], [difference])], {})], ["task t"]),
            ("partial", [([_row(["a", "b"])], {"complete": False})], ["a partial run"]),
            ("two jobs", [([_row(["a", "b"])], {"jobs": (("one", "8.14"),)}), ([], {"jobs": (("two", "9.8.0"),)})], []),
            ("missing", [([_row(["a", "b"])], {"jobs": ()})], ["one on 8.14 has no result"]),
        ):
            for index, (rows, options) in enumerate(results):
                _result(root, f"{name}/{index}", entries, rows, **options)
            found = sb.judge(os.path.join(root, name), entries, known)
            kept = sb.load_projects, sb.load_differs
            sb.load_projects, sb.load_differs = lambda: known, lambda projects: entries
            with contextlib.redirect_stdout(io.StringIO()):
                code = sb.main(["--judge", os.path.join(root, name)])
            sb.load_projects, sb.load_differs = kept
            if code != (1 if expected else 0):
                problems += fail(f"{name}: --judge exits {code}")
            if len(found) != len(expected) or any(want not in got for want, got in zip(expected, found)):
                problems += fail(f"{name}: judged {found}")
        if "another list" not in "".join(sb.judge(os.path.join(root, "used"), [entry(names=["a"])], known)):
            problems += fail("results judged by another list pass")
    return problems


def case_a_break_that_fails_no_test_is_an_error():
    with tempfile.TemporaryDirectory() as root:
        project = projects(root)["one"]
    right = {"S3 broken": seen(exit={"build": "fails"}, test={"r app.module.t()": "failed: E: no"}), "S3 restored": seen(), "S1": seen()}
    problems = 0
    try:
        sb.check_breaks(project, "8.14", right)
    except sb.CheckError as error:
        problems += fail(f"a break that works is refused: {error}")
    for build, wrong, expected in (
        ("S3 broken", seen(test={"r app.module.t()": "passed"}), "does not fail app.module.t()"),
        ("S3 broken", seen(test={"r app.other.t()": "failed: E: no"}), "does not fail app.module.t()"),
        ("S3 restored", seen(exit={"build": "fails"}), "the unmodified build fails"),
        ("S1", seen(exit={"build": "fails"}), "the unmodified build fails"),
    ):
        problems += refused(lambda b=build, w=wrong: sb.check_breaks(project, "8.14", {**right, b: w}), expected, build)
    return problems


def case_a_project_that_says_too_little_is_refused():
    problems = 0
    for changed, expected in (({"reason": None}, "has no reason"), ({"tool": '"ant"'}, "names the tool"),
                              ({"pull-request": '"9.0"'}, "a pull request runs 9.0"), ({"sibling": False}, "must break")):
        with tempfile.TemporaryDirectory() as root:
            problems += refused(lambda root=root, changed=changed: projects(root, **changed), expected, str(changed))
    return problems


def case_only_what_two_unmodified_builds_do_not_share_is_dropped():
    problems = 0
    for path, left_out in (
        ("app/build/test-results/test/TEST-app.ATest.xml", True), ("app/build/test-results/test/binary/output.bin", True),
        ("app/target/surefire-reports/app.ATest.txt", True), ("app/target/failsafe-reports/failsafe-summary.xml", True), ("app/build/resources/test/surefire-reports", False),
        ("app/build/resources/test/test-results.xml", False),
        ("app/build/reports/jacoco/test/html/app/A.html", True), ("app/build/reports/jacoco/test/html/index.html", False),
        ("app/build/reports/jacoco/test/jacocoTestReport.xml", False),
        ("app/target/site/jacoco/jacoco-resources/report.css", True), ("app/target/site/jacoco/jacoco.csv", False),
        ("app/target/site/jacoco/index.html", False),
        ("app/build/reports/tests/test/css/style.css", True), ("app/build/reports/tests/test/index.html", False),
        ("app/build/reports/checkstyle/main.xml", False), ("app/build/resources/main/static/page.html", False),
        ("app/build/reports/problems/problems-report.html", True), ("app/build/reports/problems/index.html", True),
        ("app/build/tmp/jar/MANIFEST.MF", True), ("app/build/libs/tmp.jar", False), ("app/src/tmp/build/a.txt", False),
        ("app/build/kotlin/compileKotlin/last-build.bin", True), ("app/build/classes/kotlin/main/A.class", False),
    ):
        if sb.dropped(path) != left_out:
            problems += fail(f"{path} is {'kept' if left_out else 'dropped'}")
    return problems


def case_a_page_and_coverage_data_are_told_by_being_there():
    problems = 0
    for path, data, expected in (
        ("app/build/a.exec", b"x", "coverage data"), ("app/build/a.ic", b"x", "coverage data"), ("app/build/a.exec", b"", "empty"), ("app/build/a.execx", b"x", sb.digest(b"x")),
        ("app/build/reports/tests/test/index.html", b"x", "a page"),
        ("app/target/site/jacoco/jacoco.csv", b"x", "written"), ("app/target/checkstyle-cachefile", b"x", "written"),
        ("target/rat.txt", b"x", "written"), ("app/build/kover/bin-reports/coverage-error.log", b"x", "written"), ("target/classes/brat.txt", b"x", sb.digest(b"x")),
        ("app/build/resources/main/index.html", b"x", sb.digest(b"x")),
    ):
        if sb.describe(path, data, lambda data: data) != expected:
            problems += fail(f"{path} is told as {sb.describe(path, data, lambda data: data)}")
    return problems


def case_state_left_anywhere_is_seen():
    problems = 0
    for path, expected in ((None, None), (".yoriwake/x", ".yoriwake/x"), ("project/new.txt", "new.txt"),
                           ("project/app/.gradle/yoriwake/x", "app/.gradle/yoriwake"), ("project/app/.yoriwake/x", "app/.yoriwake/x"),
                           ("home/gradle/new/x", "home/gradle/new"), ("home/new", "home/new")):
        if path == ".yoriwake/x":
            path = "project/.yoriwake/x"
        with tempfile.TemporaryDirectory() as root:
            for one in ("project/.gradle/8.14/x", "home/gradle/caches/x", *([path] if path else [])):
                os.makedirs(os.path.dirname(os.path.join(root, one)), exist_ok=True)
                with open(os.path.join(root, one), "w", encoding="utf-8"):
                    pass
            found = sb.left_behind(os.path.join(root, "project"), os.path.join(root, "home"))
        if expected not in (None, *found) or not {".gradle", ".gradle/8.14", "home/gradle/caches"} <= set(found):
            problems += fail(f"with {path}: {sorted(found)}")
    return problems


def case_a_root_build_directory_with_the_cache_report_alone_is_told_apart():
    problems = 0
    report = "build/reports/configuration-cache/a/b/configuration-cache-report.html"
    for files, told in (([report], sb.CACHE_REPORT), ([report, "build/reports/problems/p.html"], "there"), ([report, "build/x"], "there"),
                        (["build/reports/configuration-cache/x"], "there"), (["build/reports/problems/p.html"], "there")):
        with tempfile.TemporaryDirectory() as root:
            for one in files:
                os.makedirs(os.path.dirname(os.path.join(root, one)), exist_ok=True)
                with open(os.path.join(root, one), "w", encoding="utf-8"):
                    pass
            found = sb.left_behind(root, os.path.join(root, "home")).get("build")
        if found != told:
            problems += fail(f"with {files}: build is told as {found}")
    return problems


def case_the_cache_report_is_a_difference_only_where_no_run_may_write_it():
    problems = 0
    report, name = sb.CACHE_REPORT, "build"
    for without, having, cache, mode, version, passed in (
        ("absent", report, "on", "recording", "8.14", True), ("absent", report, "on", "disabled", "9.8.0", True),
        ("absent", report, "on", "disabled", "8.14", False), ("absent", report, "off", "recording", "8.14", False),
        ("absent", "there", "on", "recording", "8.14", False), (report, "absent", "on", "recording", "8.14", False),
        (report, "there", "on", "selecting", "8.14", True), (report, "there", "on", "disabled", "8.14", False),
    ):
        difference = {"kind": "left-behind", "name": name, "without": without, "with": having}
        if sb.about_the_cache_report(difference, cache, mode, version) != passed:
            problems += fail(f"{without} to {having}, cache {cache}, {mode} on {version}")
    with open(sb.REFERENCES[0], encoding="utf-8") as handle:
        said = " ".join(handle.read().split())
    if "own report under the root's `build/reports/configuration-cache/` in every run that is not disabled" not in said:
        problems += fail("the reference no longer says who writes the report")
    return problems


def case_a_report_that_is_missing_is_told_once():
    found = sb.compare(seen(), seen(report={}, output={"app/build/libs/app.jar": "abc"}))
    told = [(difference["kind"], difference["name"]) for difference in found]
    return 0 if told == [("output", "app/build/reports/r.xml")] else fail(f"told as {told}")


def case_a_date_or_a_temporary_name_of_the_android_plugin_is_dropped_and_no_other():
    problems = 0

    def held(text):
        return sb.content(text.encode(), lambda data: data)
    dated = "#Wed Dec 23 04:15:37 UTC 2026\na=1\n"
    for one, two, same in (
        (dated, dated.replace("37", "38"), True), ("#why\n" + dated, "#why\n" + dated.replace("37", "38"), True),
        (dated, dated.replace("a=1", "a=2"), False), ("a=1\n" + dated, "a=1\n" + dated.replace("37", "38"), False),
        ("#why\n" + dated, "#who\n" + dated, False),
        ("from tempAndroidManifest12.xml:2", "from tempAndroidManifest3.xml:2", True),
        ("from tempAndroidManifest12.xml:2", "from tempAndroidManifest12.xml:3", False),
        ("from AndroidManifest12.xml", "from AndroidManifest3.xml", False),
    ):
        if (held(one) == held(two)) != same:
            problems += fail(f"{one!r} and {two!r} read as {'different' if same else 'the same'}")
    return problems


def case_delete_takes_the_modules_output_and_nothing_else():
    with tempfile.TemporaryDirectory() as root:
        for path in ("build.gradle.kts", "app/build.gradle.kts", "build/a", "app/build/b", "app/src/build/c", "tools/build/d",
                     ".gradle/build/e"):
            os.makedirs(os.path.dirname(os.path.join(root, path)), exist_ok=True)
            with open(os.path.join(root, path), "w", encoding="utf-8"):
                pass
        found = sorted(os.path.relpath(path, root) for path in sb.output_directories(root, "gradle"))
    return 0 if found == ["app/build", "build"] else fail(f"would delete {found}")


def case_the_copys_path_is_dropped_and_no_other():
    clean = sb.cleaner("/work/one-8.14-off/recording")
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        real, link = os.path.join(os.path.realpath(root), "real"), os.path.join(root, "link")
        os.makedirs(real)
        os.symlink(real, link)
        if sb.cleaner(link)(f"{link}/a {real}/b") != "<copy>/a <copy>/b":
            problems += fail("a copy reached through a link keeps one of its paths")
    for text, expected in (("at /work/one-8.14-off/recording/project/a", "at <copy>/project/a"),
                           ("at /work/one-8.14-off/other/a", "at /work/one-8.14-off/other/a"),
                           (b"\x00/work/one-8.14-off/recording\x01", b"\x00<copy>\x01")):
        if clean(text) != expected:
            problems += fail(f"{text!r} became {clean(text)!r}")
    return problems


def case_an_archive_is_its_entries_and_their_bytes():
    problems = 0

    def archive(path, entries, date):
        with zipfile.ZipFile(path, "w") as handle:
            for name, data in entries:
                handle.writestr(zipfile.ZipInfo(name, date), data)
        with open(path, "rb") as handle:
            return sb.content(handle.read(), lambda data: data)
    early, late = (2026, 1, 1, 0, 0, 0), (2026, 2, 2, 0, 0, 0)
    with tempfile.TemporaryDirectory() as root:
        path = os.path.join(root, "a.jar")
        first = archive(path, [("A", b"1"), ("B", b"2")], early)
        if archive(path, [("A", b"1"), ("B", b"2")], late) != first:
            problems += fail("the time of an entry counts")
        inner = {}
        for date in (early, late):
            archive(path, [("A", b"1")], date)
            with open(path, "rb") as handle:
                inner[date] = handle.read()
        if archive(path, [("lib.jar", inner[early])], early) != archive(path, [("lib.jar", inner[late])], early):
            problems += fail("the time of an entry of an archive inside counts")
        for changed in ([("A", b"1"), ("B", b"3")], [("A", b"1")], [("A", b"1"), ("C", b"2")], [("B", b"2"), ("A", b"1")]):
            if archive(path, changed, early) == first:
                problems += fail(f"{changed} reads as the first archive")
    return problems


REPORT = """<?xml version="1.0"?><report name="app"><sessioninfo id="{id}" start="1" dump="2"/><package name="app">
<class name="app/A" sourcefilename="A.java"><method name="m" desc="()V"><counter type="LINE" missed="9" covered="9"/></method>
<counter type="LINE" missed="1" covered="{covered}"/></class><sourcefile name="A.java"><counter type="LINE" missed="1" covered="3"/>
</sourcefile></package></report>"""


def case_a_coverage_report_is_its_figures_not_its_sessions():
    base = sb.jacoco_report(REPORT.format(id="host-1", covered=3).encode())
    problems = 0
    if base != {"app/A": "LINE 3 of 4"}:
        problems += fail(f"read as {base}")
    if sb.jacoco_report(REPORT.format(id="host-2", covered=3).encode()) != base:
        problems += fail("the session counts")
    if sb.jacoco_report(REPORT.format(id="host-1", covered=2).encode()) == base:
        problems += fail("a line less covered does not count")
    return problems


GRADLE_LOG = """> Task :lib:compileJava UP-TO-DATE
> Task :app:processResources NO-SOURCE
> Task :app:compileJava

> Task :app:test

ATest > one() FAILED
    org.opentest4j.AssertionFailedError at ATest.java:10

> Task :app:other
> Task :app:test FAILED

FAILURE: Build completed with 2 failures.

1: Task failed with an exception.
-----------
* What went wrong:
Execution failed for task ':app:test'.
> There were failing tests.

* Try:
> Run with --scan.
==============================================================================

2: Task failed with an exception.
-----------
* What went wrong:
Another.

* Try:
> Run with --scan.

BUILD FAILED in 3s
Configuration cache entry stored.
"""


def case_a_gradle_log_is_read():
    problems = 0
    tasks = sb.gradle_tasks(GRADLE_LOG)
    if tasks != {":lib:compileJava": "UP-TO-DATE", ":app:processResources": "NO-SOURCE", ":app:compileJava": "executed",
                 ":app:test": "FAILED", ":app:other": "executed"}:
        problems += fail(f"tasks read as {tasks}")
    failures = sb.gradle_failures(GRADLE_LOG)
    if failures != ["Another.", "Execution failed for task ':app:test'. | > There were failing tests."]:
        problems += fail(f"failures read as {failures}")
    if sb.GRADLE_CACHE.findall(GRADLE_LOG) != ["stored"]:
        problems += fail("the configuration cache entry was not read")
    return problems


def case_only_a_named_task_may_be_up_to_date_by_chance():
    tasks = {":a": "UP-TO-DATE", ":b": "executed", ":c": "UP-TO-DATE", ":d": "SKIPPED"}
    found = sb.by_chance(tasks, [":a", ":b", ":d"])
    return 0 if found == {":a": "done", ":b": "done", ":c": "UP-TO-DATE", ":d": "SKIPPED"} else fail(f"told as {found}")


MAVEN_LOG = """[INFO] --- surefire:3.5.2:test (default-test) @ core ---
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0
[INFO] --- jacoco:0.8.13:report (reports) @ core ---
[INFO] Skipping JaCoCo execution due to missing execution data file.
[INFO] --- surefire:3.5.2:test (default-test) @ app ---
[INFO] Reactor Summary for maven-reactor 1.0:
[INFO]
[INFO] core ............................................... SUCCESS [  1.024 s]
[INFO] app ................................................ FAILURE [  2.301 s]
[INFO] report ............................................. SKIPPED
[ERROR] Failed to execute goal org.apache.maven.plugins:maven-surefire-plugin:3.5.2:test (default-test) on project app: There are test failures.
"""


def case_a_maven_log_is_read():
    problems = 0
    goals = sb.maven_goals(MAVEN_LOG)
    if goals != {"surefire:3.5.2:test (default-test) @ core": "executed", "jacoco:0.8.13:report (reports) @ core": "SKIPPED",
                 "surefire:3.5.2:test (default-test) @ app": "FAILED", "module core": "SUCCESS", "module app": "FAILURE",
                 "module report": "SKIPPED"}:
        problems += fail(f"goals read as {goals}")
    for line in ("Tests are skipped.", "No tests to run.", "Not executing Javadoc as the project is not a Java classpath-capable package"):
        if sb.maven_goals(f"[INFO] --- a:1:b (c) @ d ---\n[INFO] {line}\n") != {"a:1:b (c) @ d": "SKIPPED"}:
            problems += fail(f"a goal that says {line!r} is not read as skipped")
    if len(sb.maven_failures(MAVEN_LOG)) != 1 or "There are test failures" not in sb.maven_failures(MAVEN_LOG)[0]:
        problems += fail(f"failures read as {sb.maven_failures(MAVEN_LOG)}")
    if sb.maven_goals(MAVEN_LOG.replace("maven-surefire-plugin", "jacoco-maven-plugin")).get(
            "jacoco:3.5.2:test (default-test) @ app") != "FAILED":
        problems += fail("a plugin's short name is not Maven's")
    return problems


def case_only_the_results_this_build_wrote_are_its_tests():
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        directory = os.path.join(root, "app", "build", "test-results", "test")
        os.makedirs(directory)

        def write(name, body, at):
            path = os.path.join(directory, f"TEST-app.{name}.xml")
            with open(path, "w", encoding="utf-8") as handle:
                handle.write(f'<testsuite><testcase classname="app.{name}" name="t()">{body}</testcase></testsuite>')
            os.utime(path, ns=(at, at))
        write("Old", "", 1)
        write("Again", "", 1)
        before = sb.result_stamps(root)
        write("Again", '<failure type="E" message="in &lt;x&gt;"/>', 2)
        write("Skipped", "<skipped/>", 2)
        write("Error", '<error type="E" message="m"/></testcase><testcase classname="app.Error" name="t()">', 2)
        write("Loud", "</testcase><system-out> </system-out><system-err>x</system-err><testcase name=\"u()\">", 2)
        tests = sb.read_tests(root, before, lambda text: text)
        loud = {name.split(" ", 1)[1]: end for name, end in tests.items() if "Loud" in name or "None" in name}
        if loud != {"app.Loud.t()": "passed", "None.u()": "passed", "None system-err": "something"}:
            problems += fail(f"a suite that prints is read as {loud}")
        tests = {name: end for name, end in tests.items() if name.split(" ", 1)[1] not in loud}
        if tests != {"app/build/test-results/test app.Again.t()": "failed: E: in <x>",
                     "app/build/test-results/test app.Skipped.t()": "skipped",
                     "app/build/test-results/test app.Error.t()": "failed: E: m, then passed"}:
            problems += fail(f"read as {tests}")
    return problems


def case_a_run_that_must_find_differences_finds_those_alone():
    row = {**_row(), "differences": [{"kind": "exit", "name": "build", "without": "passes", "with": "fails"}]}
    line = sb.told(row, row["differences"][0])
    problems = 0
    with tempfile.TemporaryDirectory() as root:
        path = os.path.join(root, "expected.txt")
        for text, expected in ((f"# why\n{line}\n", 0), ("", 1), (f"{line}\nanother\n", 1), (f"{line} \n{line}x\n", 1),
                               (line.replace("fails", "passes") + "\n", 2)):
            with open(path, "w", encoding="utf-8") as handle:
                handle.write(text)
            if len(sb.expected_rows([row], path)) != expected:
                problems += fail(f"{text!r} gave {sb.expected_rows([row], path)}")
    return problems


# A build tool for whole runs: it "tests" two files, does what `behaviour.json` beside it says where the
# build script names yoriwake, and notes how it was called.
STUB = """#!{python}
import json, os, sys
here = os.path.dirname(os.path.abspath(__file__))
arguments = sys.argv[1:]
yoriwake = "yoriwake\\")" in open("build.gradle.kts").read()
does = json.load(open(os.path.join(here, "behaviour.json"))) if yoriwake else {{}}
with open(os.path.join(here, "calls.jsonl"), "a") as calls:
    calls.write(json.dumps({{"yoriwake": yoriwake, "arguments": arguments, "env": dict(os.environ)}}) + "\\n")
if arguments == ["--stop"]:
    sys.exit(0)
if yoriwake and does.get("fails with", "never") in arguments or (yoriwake and does.get("fails with") == "" and
        not any(a.startswith("-Pyoriwake") for a in arguments)):
    print("* What went wrong:\\nin " + os.getcwd() + "\\n* Try:")
    sys.exit(1)
os.makedirs("build/test-results/test", exist_ok=True)
failed = []
for name in ("module", "sibling"):
    broken = open(name + ".txt").read() != "a"
    path = "build/test-results/test/TEST-" + name + ".xml"
    if name in does.get("leaves out", []) and "-Pyoriwake.select" in arguments:
        if os.path.exists(path):
            os.remove(path)
        continue
    if broken:
        failed.append(name)
    text = ("<testsuite name='s'><testcase classname='app." + name + "' name='t()'>"
                     + ("<failure type='E' message='no'/>" if broken else "") + "</testcase></testsuite>")
    # As a test task that is up to date: what an earlier build wrote stays.
    if not os.path.exists(path) or open(path).read() != text:
        with open(path, "w") as result:
            result.write(text)
print("> Task :test" + (" FAILED" if failed else ""))
for task in does.get("tasks", []):
    print("> Task " + task)
if failed:
    print("* What went wrong:\\ntests failed in " + os.getcwd() + "\\n* Try:")
for line in does.get("prints", []):
    print(line)
for name in does.get("litters", []):
    os.makedirs(os.path.dirname(name), exist_ok=True)
    open(name, "w").close()
if "--configuration-cache" in arguments:
    flags = [a for a in arguments if a.startswith("-P") or a.startswith("--continue")]
    entry = os.path.join(".gradle", "configuration-cache", "entry" + "".join(flags))
    print("Configuration cache entry " + ("reused." if os.path.exists(entry) and not does.get("stores") else "stored."))
    os.makedirs(os.path.dirname(entry), exist_ok=True)
    open(entry, "w").close()
sys.exit(1 if failed else 0)
"""


def whole_run(arguments, behaviour=None, entries=(), environment=None, cached=False):
    """`main` over one stub project: its exit code, its result.json and the calls it made."""
    with tempfile.TemporaryDirectory() as root:
        known = projects(os.path.join(root, "projects"))
        known["one"]["breaks"] = {which: {"file": f"{which}.txt", "old": "a", "new": "b", "test": f"app.{which}.t()"}
                                  for which in ("module", "sibling")}
        known["one"]["build-cache"] = cached
        for name, text in (("settings.gradle.kts", f"// {sb.REPOSITORY_MARK}\n"), ("build.gradle.kts", f"// {sb.PLUGIN_MARK}\n"),
                           ("module.txt", "a"), ("sibling.txt", "a"), (".gitignore", "build/\n.gradle/\n")):
            with open(os.path.join(root, "projects", "one", name), "w", encoding="utf-8") as handle:
                handle.write(text)
        os.makedirs(os.path.join(root, "tool", "bin"))
        stub = os.path.join(root, "tool", "bin", "gradle")
        with open(stub, "w", encoding="utf-8") as handle:
            handle.write(STUB.format(python=sys.executable))
        os.chmod(stub, 0o755)
        with open(os.path.join(root, "tool", "bin", "behaviour.json"), "w", encoding="utf-8") as handle:
            json.dump(behaviour or {}, handle)
        expect = os.path.join(root, "expected.txt")
        with open(expect, "w", encoding="utf-8") as handle:
            handle.write("another difference\n")
        kept = sb.load_projects, sb.load_differs, sb.Setup.distribution, sb.time.sleep
        sb.load_projects, sb.load_differs = lambda: known, lambda projects: list(entries)
        sb.Setup.distribution, sb.time.sleep = lambda self, tool, version: os.path.join(root, "tool"), lambda seconds: None
        os.environ.update(environment or {})
        try:
            with contextlib.redirect_stdout(io.StringIO()):
                code = sb.main([expect if argument == "EXPECT" else argument for argument in arguments]
                               + ["--version", "9.9.9", "--repo", root, "--work", os.path.join(root, "work")])
        finally:
            sb.load_projects, sb.load_differs, sb.Setup.distribution, sb.time.sleep = kept
            for name in environment or {}:
                del os.environ[name]
        result = os.path.join(root, "work", "result.json")
        with open(os.path.join(root, "tool", "bin", "calls.jsonl"), encoding="utf-8") as handle:
            calls = [json.loads(line) for line in handle]
        if not os.path.exists(result):
            return code, None, calls
        with open(result, encoding="utf-8") as handle:
            found = json.load(handle)
        with open(os.path.join(root, "work", "logs", "observations.json"), encoding="utf-8") as handle:
            found["observations"] = json.load(handle)
        return code, found, calls


def case_a_whole_run_ends_as_what_it_found():
    task = {"kind": "task", "names": [":extra"], "without": "absent", "with": "executed", "projects": ["one"],
            "modes": ["recording"], "builds": ["S1"], "reference": "", "versions": ["8.14"], "caches": ["off"]}
    first = ["--steps", "S1", "--configuration-cache", "off", "--modes"]
    problems = 0
    for what, arguments, behaviour, entries, code, differences in (
        ("equal builds", [], {}, (), 0, []),
        ("a task more", [*first, "recording"], {"tasks": [":extra"]}, (), 1, [":extra"]),
        ("a listed task more", [*first, "recording"], {"tasks": [":extra"]}, (task,), 0, []),
        ("a task listed for another mode", [*first, "disabled"], {"tasks": [":extra"]}, (task,), 1, [":extra"]),
        ("a failing mode", [*first, "observing"], {"fails with": "-Pyoriwake.observe"}, (), 1, ["build", "cause"]),
        ("a recording that fails before the mode", [*first, "selecting"], {"fails with": ""}, (), 1, ["the recording before S1"]),
        ("a passing test left out", ["--modes", "selecting", "--steps", "S3", "--configuration-cache", "off"],
         {"leaves out": ["sibling"]}, (), 1, ["build/test-results/test app.sibling.t()"]),
        ("a failing test left out", ["--modes", "selecting", "--steps", "S3", "--configuration-cache", "off"],
         {"leaves out": ["module"]}, (), 1, ["build/test-results/test app.module.t()", "build", "cause"]),
        ("a file left in the tree", [*first, "recording"], {"litters": ["new/file"]}, (), 1, ["new/file", "new"]),
        ("a notice printed", [*first, "recording"], {"prints": [sb.NOTICES[0] + ", more"]}, (), 1, [sb.NOTICES[0]]),
        ("an entry stored where one was there", ["--configuration-cache", "on", "--modes", "recording", "--steps", "S1,S2"],
         {"stores": True}, (), 1, ["entry"]),
        ("another difference than the one expected", [*first, "recording", "--expect", "EXPECT"], {}, (), 1, []),
    ):
        got, result, _ = whole_run(arguments, behaviour, entries)
        found = [difference["name"] for row in result["rows"] for difference in row["differences"]] if result else None
        if what == "a passing test left out":
            found = sorted(set(found or []))
        elif what == "a failing test left out":
            lost = [difference["with"] for row in result["rows"] for difference in row["differences"] if "LOST" in difference["with"]]
            found = found[:3] if lost else found
        if got != code or found != differences:
            problems += fail(f"{what}: exit {got}, differences {found}")
    return problems


def case_a_break_the_project_does_not_notice_stops_a_whole_run():
    kept = sb.Copy.edit
    sb.Copy.edit = lambda self, which, back=False: None
    try:
        code, result, _ = whole_run([])
    finally:
        sb.Copy.edit = kept
    return 0 if (code, result) == (2, None) else fail(f"exit {code}, a result: {result is not None}")


def case_a_whole_run_reads_only_what_each_build_did():
    """The second of two equal builds ran no test, and a mode that recorded before its first step stores its
    own configuration cache entry, as the unmodified build it is compared with does."""
    code, result, _ = whole_run(["--modes", "recording,selecting", "--configuration-cache", "on"], cached=True)
    problems = 0 if code == 0 else fail(f"equal builds differ: {[row['differences'] for row in result['rows']]}")
    for observation in result["observations"]:
        for side in ("without", "with"):
            tests = {build: len(seen["test"]) for build, seen in observation[side].items()}
            if tests["S1"] != 2 or tests["S2"] != 0 or tests["S3 broken"] != 1:
                problems += fail(f"{observation['mode']}, {side} yoriwake: tests read {tests}")
    return problems


def case_every_mode_step_and_cache_setting_runs_with_its_flags():
    """The flags are the documented ones; a mode without its flag would compare a recording again."""
    problems = 0
    _, result, calls = whole_run([], environment={"ORG_GRADLE_PROJECT_yoriwake.fullRun": "true"})
    rows = {(row["cache"], row["mode"], row["build"]) for row in result["rows"]}
    wanted = {(cache, mode, build) for cache in ("off", "on") for mode in ("disabled", "recording", "observing", "selecting")
              for build in ("S1", "S2", "S3 broken", "S3 restored", "S4 broken", "S4 restored")}
    if rows != wanted or not result["complete"]:
        problems += fail(f"a full run is complete: {result['complete']}, without {sorted(wanted - rows)}")
    called = {True: {}, False: {}}
    if sum(call["arguments"] == ["--stop"] for call in calls) != 13:
        problems += fail("a copy's daemons are not stopped once it is done")
    for call in calls:
        flags = tuple(argument for argument in call["arguments"] if argument.startswith("-Pyoriwake"))
        key = (flags, "--configuration-cache" in call["arguments"])
        if call["arguments"] != ["--stop"]:
            called[call["yoriwake"]][key] = called[call["yoriwake"]].get(key, 0) + 1
        if "--no-watch-fs" not in call["arguments"] and call["arguments"] != ["--stop"]:
            problems += fail(f"a build relies on file watching, which can miss the break: {call['arguments']}")
        if any("yoriwake" in name for name in call["env"]) or call["env"]["TZ"] != "UTC":
            problems += fail("the caller's own flags reach a build")
        if not call["env"]["GRADLE_USER_HOME"].endswith(("home/gradle", "dependencies/gradle")):
            # Stopping included: that ends every daemon of the version in the user home it is given.
            problems += fail(f"{call['arguments']} ran in {call['env']['GRADLE_USER_HOME']}")
    # Six builds a mode; observing and selecting record once before, without a flag.
    each = {("-Pyoriwake.disabled",): 6, (): 8, ("-Pyoriwake.observe",): 6, ("-Pyoriwake.select",): 6}
    if called[True] != {(flags, cache): count for flags, count in each.items() for cache in (False, True)}:
        problems += fail(f"with yoriwake, called {called[True]}")
    # Two unmodified copies, and the one build that downloads.
    if called[False] != {((), False): 13, ((), True): 12}:
        problems += fail(f"without yoriwake, called {called[False]}")
    if {call["arguments"].count("--continue") for call in calls} != {0, 1}:
        problems += fail("no broken build goes on past its first failure, or every build does")
    _, result, _ = whole_run(["--tier", "pull-request", "one"])
    if result is None or {(row["cache"], row["mode"], row["build"]) for row in result["rows"]} != {
            ("off", mode, build) for mode in ("recording", "selecting") for build in ("S1", "S2", "S4 broken")} \
            or result["complete"]:
        problems += fail("a pull request's run is not recording and selecting over S1, S2 and the sibling's break")
    if sb.FLAGS["maven"] != {"disabled": ["-Dyoriwake.enabled=false"], "recording": [], "observing": ["-Dyoriwake.observe"],
                             "selecting": ["-Dyoriwake.select"]}:
        problems += fail(f"on Maven the modes run with {sb.FLAGS['maven']}")
    if sb.cache_settings({"tool": "maven"}) != ("off",):
        problems += fail("a Maven project runs with a configuration cache")
    return problems


NO_BREAKS = {"module": {"test": ""}, "sibling": {"test": ""}}


def case_a_copy_with_a_build_cache_is_compared_with_one_that_built_before():
    kept, asked = sb.Job.observed, []

    def observed(self, name, yoriwake=False, flags=(), builds_first=False):
        asked.append((name, builds_first))
        # Only what built before is like it.
        return {"S1": seen(task={":app:test": "FROM-CACHE" if builds_first and self.project["build-cache"] else "executed"})}
    sb.Job.observed = observed
    try:
        for cached, expected in ((True, [("unmodified", False), ("unmodified-built", True), ("recording", False), ("selecting", True)]),
                                 (False, [("unmodified", False), ("recording", False), ("selecting", True)])):
            asked.clear()
            job = sb.Job({"name": "one", "tool": "gradle", "build-cache": cached, "breaks": NO_BREAKS}, "8.14", "off", None, ["S1"], True)
            with contextlib.redirect_stdout(io.StringIO()):
                rows, _ = sb.run_job(job, ["recording", "selecting"], False, [], {})
            if any(row["differences"] for row in rows):
                return fail(f"with a build cache {cached}: {rows}")
            if asked != expected:
                return fail(f"with a build cache {cached}, ran {asked}")
    finally:
        sb.Job.observed = kept
    return 0


def case_two_unmodified_builds_that_differ_stop_the_check():
    kept = sb.Job.observed
    sb.Job.observed = lambda self, name, **options: {"S1": seen(git={"new": "??"} if name.endswith("again") else {})}
    try:
        job = sb.Job({"name": "one", "breaks": NO_BREAKS}, "8.14", "off", None, ["S1"], True)
        return refused(lambda: job.reference("unmodified", twice=True), "two unmodified builds have 1 differences", "an unstable project")
    finally:
        sb.Job.observed = kept


def case_the_output_tree_is_read_below_each_module_s_output():
    with tempfile.TemporaryDirectory() as root:
        for path, text in (("app/build/libs/a.txt", "x " + os.path.realpath(root)), ("app/build/tmp/b", "x"), ("app/notes/c", "x"),
                           ("app/build/reports/r.xml", REPORT.format(id="host", covered=3)), ("app/build/reports/other.xml", "<report />")):
            os.makedirs(os.path.dirname(os.path.join(root, path)), exist_ok=True)
            with open(os.path.join(root, path), "w", encoding="utf-8") as handle:
                handle.write(text)
        outputs, reports = sb.read_outputs(root, "gradle", sb.cleaner(root))
    problems = 0
    if outputs != {"app/build/libs/a.txt": sb.digest(b"x <copy>"), "app/build/reports/r.xml": "a report",
                   "app/build/reports/other.xml": sb.digest(b"<report />")}:
        problems += fail(f"output read as {outputs}")
    if reports != {"app/build/reports/r.xml app/A": "LINE 3 of 4"}:
        problems += fail(f"reports read as {reports}")
    return problems


def case_a_file_that_only_starts_like_an_archive_is_its_bytes():
    data = b"PK\x03\x04 no archive"
    return 0 if sb.content(data, lambda text: text) == sb.digest(data) else fail("read as an archive")


def case_the_unmodified_copy_never_names_the_plugin():
    """Every project marks where yoriwake goes, and names it nowhere else."""
    problems = 0
    for name, project in sb.load_projects().items():
        with tempfile.TemporaryDirectory() as root:
            setup = sb.Setup(root, os.path.join(root, "dependencies"), "9.9.9", [root])
            for version in project["versions"]:
                texts = {}
                for yoriwake in (False, True):
                    made = sb.Copy(project, version, "off", f"yoriwake-{yoriwake}", setup, yoriwake)
                    if made.definition["tool"] == "maven":
                        made.setup.distribution = lambda tool, version: "/maven"
                        tail = [part for part in made.command(["verify"]) if "repo.local.tail" in part][0]
                        if (os.path.realpath(root) + "," in tail) != yoriwake:
                            problems += fail(f"{name}: the copy without yoriwake can resolve it, or the other cannot: {tail}")
                    texts[yoriwake] = {}
                    for path, _, files in os.walk(made.project):
                        if ".git" in path.split(os.sep):
                            continue
                        for file in files:
                            with open(os.path.join(path, file), encoding="utf-8") as handle:
                                texts[yoriwake][os.path.relpath(os.path.join(path, file), made.project)] = handle.read()
                plain = "\n".join(texts[False].values()).replace(sb.PLUGIN_MARK, "").replace(sb.REPOSITORY_MARK, "")
                if "yoriwake" in plain.lower():
                    problems += fail(f"{name}: the unmodified copy names yoriwake")
                if "9.9.9" not in "".join(texts[True].values()) or "@android@" in plain:
                    problems += fail(f"{name} on {version}: the plugin or a version is not filled in")
                if {k: len(v.splitlines()) for k, v in texts[True].items()} != {k: len(v.splitlines()) for k, v in texts[False].items()}:
                    problems += fail(f"{name}: the two copies' lines do not number the same")
                for which in project["breaks"]:
                    before = copy.deepcopy(texts[False])
                    made.edit(which)
                    made.edit(which, back=True)
                    with open(os.path.join(made.project, project["breaks"][which]["file"]), encoding="utf-8") as handle:
                        if handle.read() != before[project["breaks"][which]["file"]]:
                            problems += fail(f"{name}: putting the {which} break back leaves another file")
    return problems


def case_the_list_on_disk_is_valid():
    try:
        sb.load_differs()
    except sb.CheckError as error:
        return fail(str(error))
    return 0


CASES = [value for name, value in sorted(globals().items()) if name.startswith("case_")]


def test_every_case():
    problems = 0
    for case in CASES:
        print(case.__name__)
        problems += case()
    assert problems == 0, f"{problems} failed"


if __name__ == "__main__":
    test_every_case()
    print(f"{len(CASES)} cases passed")
