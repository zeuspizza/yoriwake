"""
Tests for the process runner, which had no tests at all and one portability bug because of it.

`bench/logs/` is gitignored, so on a fresh clone it does not exist -- and `run` opened its log
there without creating the directory. Every caller died on its FIRST command with a
FileNotFoundError naming a log file rather than the work it was trying to do. A machine that had
ever run the harness before could not reproduce it.

Cases are named case_* and RETURN a count of failed checks, following test_run.py: a function that
returned instead of asserting would be collected by pytest and pass however many checks failed. The
single test_* entry point below asserts.
"""

import contextlib
import io
import os
import shutil
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import process  # noqa: E402


def case_a_log_directory_that_does_not_exist_yet_is_created():
    """The fresh-clone case. `bench/logs/` is gitignored and nothing else creates it."""
    failures = 0
    scratch = tempfile.mkdtemp(prefix="yoriwake-process-tests-")
    try:
        log = os.path.join(scratch, "does", "not", "exist", "yet", "run.log")
        code, seconds = process.run([sys.executable, "-c", "print('ran')"], scratch, log)
        if code != 0:
            print(f"  FAIL: the command did not run (exit {code})")
            failures += 1
        if not os.path.isfile(log):
            print(f"  FAIL: no log was written at {log}")
            return failures + 1
        with open(log, encoding="utf-8") as handle:
            if "ran" not in handle.read():
                print("  FAIL: the log does not carry the command's output")
                failures += 1
        if seconds < 0:
            print(f"  FAIL: negative duration {seconds}")
            failures += 1
    finally:
        shutil.rmtree(scratch, ignore_errors=True)
    return failures


def case_a_log_path_with_no_directory_component_still_runs():
    """A bare filename has no parent to create; makedirs must not choke on the empty string."""
    failures = 0
    scratch = tempfile.mkdtemp(prefix="yoriwake-process-tests-")
    cwd = os.getcwd()
    try:
        os.chdir(scratch)
        code, _ = process.run([sys.executable, "-c", "print('bare')"], scratch, "bare.log")
        if code != 0:
            print(f"  FAIL: the command did not run (exit {code})")
            failures += 1
        if not os.path.isfile(os.path.join(scratch, "bare.log")):
            print("  FAIL: no log was written for a bare filename")
            failures += 1
    finally:
        os.chdir(cwd)
        shutil.rmtree(scratch, ignore_errors=True)
    return failures


def case_a_nonzero_exit_is_returned_rather_than_raised():
    """A red test suite exits non-zero and is still a measurement. `run` reports, never raises."""
    failures = 0
    scratch = tempfile.mkdtemp(prefix="yoriwake-process-tests-")
    try:
        log = os.path.join(scratch, "logs", "failing.log")
        code, _ = process.run([sys.executable, "-c", "raise SystemExit(3)"], scratch, log)
        if code != 3:
            print(f"  FAIL: expected exit 3 to be returned, got {code}")
            failures += 1
    finally:
        shutil.rmtree(scratch, ignore_errors=True)
    return failures




def case_a_silent_command_that_writes_progress_is_not_stalled():
    """The armeria case. Gradle prints nothing for the whole of a long test task.

    Before `progress_paths`, silence on stdout WAS the stall signal, so a suite that had said
    nothing for the window was killed however hard it was working. This drives the shape directly:
    a command that never writes to its log but keeps touching a watched file must survive.
    """
    failures = 0
    scratch = tempfile.mkdtemp(prefix="yoriwake-process-tests-")
    try:
        watched = os.path.join(scratch, "binary")
        os.makedirs(watched)
        marker = os.path.join(watched, "results.bin").replace("\\", "/")
        # Says nothing, writes steadily, then exits 0 -- a long silent test task in miniature.
        script = (
            "import time\n"
            "for i in range(20):\n"
            f"    open({marker!r}, 'a').write('x')\n"
            "    time.sleep(0.1)\n"
        )
        code, _ = process.run([sys.executable, "-c", script], scratch,
                              os.path.join(scratch, "run.log"),
                              stall_seconds=0.5, progress_paths=[watched], poll_seconds=0.1)
        if code == process.STALLED:
            print("  FAIL: a working build that wrote progress was killed as stalled")
            failures += 1
        elif code != 0:
            print(f"  FAIL: expected a clean exit, got {code}")
            failures += 1
    finally:
        shutil.rmtree(scratch, ignore_errors=True)
    return failures


def case_a_silent_command_that_writes_nothing_is_still_stalled():
    """The guard must keep working. spring-core parked forever on a latch and only this caught it."""
    failures = 0
    scratch = tempfile.mkdtemp(prefix="yoriwake-process-tests-")
    try:
        watched = os.path.join(scratch, "binary")
        os.makedirs(watched)
        code, _ = process.run([sys.executable, "-c", "import time; time.sleep(60)"], scratch,
                              os.path.join(scratch, "run.log"),
                              stall_seconds=0.5, progress_paths=[watched], poll_seconds=0.1)
        if code != process.STALLED:
            print(f"  FAIL: a genuinely silent, idle build was not caught (exit {code})")
            failures += 1
    finally:
        shutil.rmtree(scratch, ignore_errors=True)
    return failures


def _silent(seconds, ps, stall_seconds=0.5):
    """(exit code, output) of a silent command that runs for `seconds` in a directory `app`, with
    `ps(app)` in place of each listing of the machine's processes."""
    scratch = tempfile.mkdtemp(prefix="yoriwake-process-tests-")
    app = os.path.join(scratch, "app")
    os.makedirs(app)
    original = process.sweep_data.ps_listing
    process.sweep_data.ps_listing = lambda: ps(app)
    out = io.StringIO()
    try:
        with contextlib.redirect_stdout(out):
            code, _ = process.run([sys.executable, "-c", f"import time; time.sleep({seconds})"], app,
                                  os.path.join(scratch, "run.log"), stall_seconds=stall_seconds,
                                  poll_seconds=0.1)
    finally:
        process.sweep_data.ps_listing = original
        shutil.rmtree(scratch, ignore_errors=True)
    return code, out.getvalue()


def _worker(directory, number=1):
    """A test JVM's command line as Gradle writes it."""
    return (f"/jdk/bin/java -Dorg.gradle.internal.worker.tmpdir={directory}/build/tmp/test/work "
            "@/gradle-home/.tmp/gradle-worker-classpath1txt -Xmx512m "
            f"worker.org.gradle.process.internal.worker.GradleWorkerMain 'Gradle Test Executor {number}'")


def case_a_silent_build_that_starts_test_jvms_is_not_stalled():
    """micrometer's isolated recording: a test retry started a JVM for every test class, all but one
    of them empty, and was killed at ten silent minutes."""
    pids = iter(range(100, 10000))
    code, _ = _silent(2, lambda app: [(next(pids), 1, _worker(app))])
    if code != 0:
        print(f"  FAIL: a silent build that kept starting test JVMs was stopped as stalled (exit {code})")
        return 1
    return 0


def case_test_jvms_that_are_no_news_do_not_keep_a_silent_build_alive():
    failures = 0
    pids = iter(range(100, 10000))
    for name, ps in (
        ("the same test JVM", lambda app: [(7, 1, _worker(app))]),
        ("a test JVM that ends", lambda app: [(p, 1, _worker(app)) for p in (7, 8) if p == 7 or next(pids) < 102]),
        ("new test JVMs of another build", lambda app: [(next(pids), 1, _worker(app + "-other"))]),
        ("new processes of this build that run no test",
         lambda app: [(next(pids), 1, _worker(app).replace("Test Executor", "Worker Daemon"))]),
        ("no process", lambda app: []),
        ("no listing", lambda app: None),
    ):
        code, output = _silent(10, ps)
        if code != process.STALLED or "no new test JVM seen" not in output:
            print(f"  FAIL: {name} kept a silent build from being stopped (exit {code}): {output!r}")
            failures += 1
    return failures


def case_a_listing_without_a_known_jvm_does_not_make_it_new():
    failures = 0
    for name, missing in (("that failed", None), ("that left it out", [])):
        listings = iter(range(10000))
        code, _ = _silent(10, lambda app: missing if next(listings) % 2 else [(7, 1, _worker(app))])
        if code != process.STALLED:
            print(f"  FAIL: a listing {name} made the same test JVM new again (exit {code})")
            failures += 1
    return failures


def case_the_process_list_is_read_whole_or_said_to_be_unreadable():
    """With a stand-in `ps`: the real one's answer depends on what else runs on the machine."""
    failures = 0
    scratch = tempfile.mkdtemp(prefix="yoriwake-process-tests-")
    path = os.environ.get("PATH", "")
    try:
        ps = os.path.join(scratch, "ps")
        os.environ["PATH"] = scratch + os.pathsep + path
        for name, script, expected in (
            # Without -ww a `ps` may cut the command line, and with it the path that tells whose JVM it is.
            ("a command line that is no UTF-8", "case \"$*\" in *-ww*) printf '7 20 java caf\\351 x\\n';; esac",
             [(7, 20, "java caf\ufffd x")]),
            ("a `ps` that fails", "echo '7 20 java'; exit 1", None),
        ):
            with open(ps, "w", encoding="utf-8") as handle:
                handle.write(f"#!/bin/sh\n{script}\n")
            os.chmod(ps, 0o755)
            got = process.sweep_data.ps_listing()
            if got != expected:
                print(f"  FAIL: {name} was listed as {got!r}, expected {expected!r}")
                failures += 1
    finally:
        os.environ["PATH"] = path
        shutil.rmtree(scratch, ignore_errors=True)
    return failures


def case_a_test_jvm_is_found_by_either_name_of_its_directory():
    """A checkout reached through a link: Gradle writes the resolved path or the one it was given."""
    failures = 0
    scratch = os.path.realpath(tempfile.mkdtemp(prefix="yoriwake-process-tests-"))
    original = process.sweep_data.ps_listing
    try:
        real, link = os.path.join(scratch, "real"), os.path.join(scratch, "link")
        os.makedirs(real)
        os.symlink(real, link)
        process.sweep_data.ps_listing = lambda: [(1, 1, _worker(real)), (2, 1, _worker(link))]
        if process.test_jvms(link) != {1, 2}:
            print(f"  FAIL: of the two names of one directory, {process.test_jvms(link)} were found")
            failures += 1
    finally:
        process.sweep_data.ps_listing = original
        shutil.rmtree(scratch, ignore_errors=True)
    return failures


def case_a_stalled_build_is_dumped_before_it_is_killed():
    """On a runner the build is gone by the time the log is read; only a dump taken first says
    whether the test worker was parked or slow."""
    failures = 0
    scratch = tempfile.mkdtemp(prefix="yoriwake-process-tests-")
    calls = []
    original = process.dump_threads
    process.dump_threads = lambda log_path: calls.append(log_path) or []
    try:
        log = os.path.join(scratch, "run.log")
        code, _ = process.run([sys.executable, "-c", "import time; time.sleep(60)"], scratch, log,
                              stall_seconds=0.5, poll_seconds=0.1)
        if code != process.STALLED or calls != [log]:
            print(f"  FAIL: a stalled build was not dumped before the kill (exit {code}, {calls})")
            failures += 1
    finally:
        process.dump_threads = original
        shutil.rmtree(scratch, ignore_errors=True)
    return failures


def case_a_build_killed_at_the_timeout_is_filed_as_stalled():
    """A build that never goes quiet and runs past the limit was killed, and measured nothing."""
    failures = 0
    scratch = tempfile.mkdtemp(prefix="yoriwake-process-tests-")
    calls = []
    original = process.dump_threads
    process.dump_threads = lambda log_path: calls.append(log_path) or []
    try:
        log = os.path.join(scratch, "run.log")
        busy = "import time\nwhile True:\n    print('.', flush=True)\n    time.sleep(0.05)"
        code, _ = process.run([sys.executable, "-c", busy], scratch, log, timeout=1,
                              stall_seconds=60, poll_seconds=0.1)
        if code != process.STALLED or calls != [log]:
            print(f"  FAIL: a build killed at the timeout was not dumped and filed as stalled "
                  f"(exit {code}, {calls})")
            failures += 1
        code, _ = process.run([sys.executable, "-c", "print('ok')"], scratch, log, timeout=30,
                              poll_seconds=0.1)
        if code != 0:
            print(f"  FAIL: a build that finished inside the timeout returned {code}")
            failures += 1
    finally:
        process.dump_threads = original
        shutil.rmtree(scratch, ignore_errors=True)
    return failures


def case_a_watched_path_that_does_not_exist_is_survivable():
    """A test task that has not created its results directory yet is the normal starting state."""
    failures = 0
    scratch = tempfile.mkdtemp(prefix="yoriwake-process-tests-")
    try:
        missing = os.path.join(scratch, "never", "created")
        code, _ = process.run([sys.executable, "-c", "print('ok')"], scratch,
                              os.path.join(scratch, "run.log"), progress_paths=[missing])
        if code != 0:
            print(f"  FAIL: an absent watched path broke the run (exit {code})")
            failures += 1
    finally:
        shutil.rmtree(scratch, ignore_errors=True)
    return failures



def _dump(directory, pid, threads):
    """A jstack dump with these (name, cpu seconds) threads, all `elapsed` 2476 s."""
    path = os.path.join(directory, f"capture.log.stall-{pid}.log")
    with open(path, "w", encoding="utf-8") as handle:
        handle.write("Full thread dump OpenJDK 64-Bit Server VM:\n\n")
        for i, (name, seconds) in enumerate(threads):
            handle.write(f'"{name}" #{i} prio=5 os_prio=0 cpu={seconds * 1000:.2f}ms elapsed=2476.25s '
                         f'tid=0x0 nid={i} runnable\n\n')
    return path


def case_a_killed_jvm_says_where_its_cpu_went():
    """bitwarden-android's test JVM was killed for silence while it collected garbage; seven dumps had
    to be read by hand to see it."""
    failures = 0
    scratch = tempfile.mkdtemp(prefix="yoriwake-process-tests-")
    try:
        cases = (
            ("9261", [("GC Thread#0", 1800), ("G1 Conc#0", 618), ("VM Thread", 1492), ("Test worker", 139),
                      ("C2 CompilerThread0", 550)], "test worker 9261: GC 53%, VM thread 32%, other 15% -- collecting garbage"),
            ("1", [("VM Thread", 900), ("GC Thread#0", 100), ("main", 300)], "at safepoints"),
            ("2", [("GC Thread#0", 400), ("VM Thread", 400), ("main", 600)], "collecting garbage or at safepoints"),
            ("3", [("main", 20), ("GC Thread#0", 10)], "parked"),
            ("4", [("Test worker", 2000), ("GC Thread#0", 300), ("VM Thread", 100)], "working"),
        )
        for pid, threads, expected in cases:
            got = process.describe_dumps([_dump(scratch, pid, threads)])
            if expected not in got:
                print(f"  FAIL: JVM {pid} read as {got!r}, expected {expected!r}")
                failures += 1
        old = os.path.join(scratch, "capture.log.stall-5.log")
        with open(old, "w", encoding="utf-8") as handle:
            handle.write('"main" #1 prio=5 os_prio=0 tid=0x0 nid=1 runnable\n')
        if process.describe_dumps([old]) != "":
            print("  FAIL: a dump without cpu= figures was read as something")
            failures += 1
        both = process.describe_dumps([_dump(scratch, "7", [("main", 900)]),
                                       _dump(scratch, "8", [("Test worker", 900)])])
        if not both.startswith("test worker 8"):
            print(f"  FAIL: the test JVM is not listed first: {both!r}")
            failures += 1
    finally:
        shutil.rmtree(scratch, ignore_errors=True)
    return failures


def case_a_stall_line_carries_the_reading_and_prints_without_one():
    failures = 0
    scratch = tempfile.mkdtemp(prefix="yoriwake-process-tests-")
    original = process.dump_threads
    try:
        log = os.path.join(scratch, "run.log")
        for dumps, expected in (([_dump(scratch, "9", [("Test worker", 10), ("GC Thread#0", 900)])],
                                 "test worker 9: GC 99%"), ([], "no JVM thread dump could be taken")):
            process.dump_threads = lambda log_path, dumps=dumps: dumps
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                process.run([sys.executable, "-c", "import time; time.sleep(60)"], scratch, log,
                            stall_seconds=0.5, poll_seconds=0.1)
            if expected not in out.getvalue():
                print(f"  FAIL: the STALLED line lacks {expected!r}: {out.getvalue()!r}")
                failures += 1
    finally:
        process.dump_threads = original
        shutil.rmtree(scratch, ignore_errors=True)
    return failures

CASES = (case_a_log_directory_that_does_not_exist_yet_is_created,
         case_a_log_path_with_no_directory_component_still_runs,
         case_a_nonzero_exit_is_returned_rather_than_raised,
         case_a_silent_command_that_writes_progress_is_not_stalled,
         case_a_silent_command_that_writes_nothing_is_still_stalled,
         case_a_silent_build_that_starts_test_jvms_is_not_stalled,
         case_test_jvms_that_are_no_news_do_not_keep_a_silent_build_alive,
         case_a_listing_without_a_known_jvm_does_not_make_it_new,
         case_the_process_list_is_read_whole_or_said_to_be_unreadable,
         case_a_test_jvm_is_found_by_either_name_of_its_directory,
         case_a_stalled_build_is_dumped_before_it_is_killed,
         case_a_build_killed_at_the_timeout_is_filed_as_stalled,
         case_a_killed_jvm_says_where_its_cpu_went,
         case_a_stall_line_carries_the_reading_and_prints_without_one,
         case_a_watched_path_that_does_not_exist_is_survivable)


def main():
    failed = 0
    for case in CASES:
        print(case.__name__)
        failed += case()
    if failed:
        print(f"\nFAILURES: {failed} failed checks")
    else:
        print("\nall passed: 0 failed checks")
    return failed


def test_process():
    assert main() == 0


if __name__ == "__main__":
    sys.exit(1 if main() else 0)
