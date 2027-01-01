"""Each reader of a build's JUnit XML leaves out the tests `reportDeselected` added to it."""
import os
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import history_replay  # noqa: E402
import maven_build  # noqa: E402
import qualify  # noqa: E402
import recall_check  # noqa: E402
import run as harness  # noqa: E402

REPORT = """<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="dev.ATest" tests="4" skipped="2" failures="1" errors="0" timestamp="t" hostname="h" time="1.5">
  <properties/>
  <testcase name="ran()" classname="dev.ATest" time="1.0"/>
  <testcase name="failed()" classname="dev.ATest" time="0.5">
    <failure message="no" type="E">E</failure>
  </testcase>
  <testcase name="disabled()" classname="dev.ATest" time="0.0">
    <skipped message="not selected: by me"/>
  </testcase>
  <testcase name="left()" classname="dev.ATest" time="0.0">
    <skipped message="not selected: SKIPPED">yoriwake left this test out of the run.</skipped>
  </testcase>
  <system-out><![CDATA[
    <skipped message="not selected: SKIPPED"/>
]]></system-out>
  <system-err><![CDATA[]]></system-err>
</testsuite>
"""
RAN = {("dev.ATest", "ran"), ("dev.ATest", "failed"), ("dev.ATest", "disabled")}


def expect(what, found, wanted):
    if found == wanted:
        return 0
    print(f"  FAIL: {what}: {found}, not {wanted}")
    return 1


def report_in(root, *directory):
    path = os.path.join(root, *directory)
    os.makedirs(path)
    with open(os.path.join(path, "TEST-dev.ATest.xml"), "w", encoding="utf-8") as handle:
        handle.write(REPORT)
    return os.path.join(path, "TEST-dev.ATest.xml")


def main():
    failures = 0
    with tempfile.TemporaryDirectory() as root:
        gradle = report_in(root, "lib", "build", "test-results", "test")
        report_in(root, "lib", "target", "surefire-reports")
        bare = {(cls, name.removesuffix("()")) for cls, name in RAN}

        ran, failed = harness.results_of(root, "lib", 0, "test", log_path=os.path.join(root, "run.log"),
                                         task_path=":lib:test")
        failures += expect("run.py's ran", ran, bare)
        failures += expect("run.py's failed", failed, {("dev.ATest", "failed")})
        ran, _ = recall_check.results(root, "lib", 0)
        failures += expect("recall_check.py's ran", ran, {(cls, name + "()") for cls, name in RAN})
        ran, _ = maven_build.read_results(root, "lib", 0, "surefire-reports")
        failures += expect("maven_build.py's ran", ran, bare)
        report = history_replay.read_reports([gradle], 0)
        failures += expect("history_replay.py's skipped", report.skipped, 1)
        failures += expect("history_replay.py's ran", sum(report.counts.values()), 2)
        failures += expect("qualify.py's Gradle tests", qualify.test_counts(root, "lib", "test", 0)[:2], (3, 1))
        failures += expect("qualify.py's Maven tests",
                           qualify.maven_test_counts(root, "lib", "surefire-reports", 0)[:2], (3, 1))
    print("FAILED" if failures else "ok")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
