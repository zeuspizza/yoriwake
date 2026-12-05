"""
Tests for the progress lines: the bar and counts, an estimate only once a unit is done, the
throttle that still prints the last unit, a count without a bar when the total is unknown, the
heartbeat of a wait with no units, and the command line printing what the class prints.

Run with `python bench/test_progress.py`, or under pytest.
"""

import io
import os
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import progress  # noqa: E402


class Clock:
    def __init__(self):
        self.now = 1000.0

    def __call__(self):
        return self.now


def test_bars():
    assert progress.line(0, 13, "rows", 0, "slice 2/4") == \
        "progress: slice 2/4: [--------------------] 0/13 rows, 0 min"
    assert progress.line(7, 13, "rows", 41 * 60) == \
        "progress: [##########----------] 7/13 rows, 41 min, ~35 min left"
    assert progress.line(13, 13, "rows", 80 * 60) == \
        "progress: [####################] 13/13 rows, 80 min"


def test_units_done_before_the_start_are_left_out_of_the_estimate():
    # 10 of 20 done before the start, 5 more in 10 minutes: 5 left take another 10.
    assert progress.line(15, 20, "commits", 600, initial=10) == \
        "progress: [###############-----] 15/20 commits, 10 min, ~10 min left"
    assert progress.line(10, 20, "commits", 600, initial=10).endswith("10/20 commits, 10 min")


def test_each_counts_a_continued_item_but_not_one_broken_out_of():
    ended = []
    for item in progress.each("abcd", lambda: ended.append(len(ended) + 1)):
        if item == "b":
            continue
        if item == "c":
            break
    assert ended == [1, 2], ended


def test_unknown_total_prints_counts_without_a_bar():
    assert progress.line(4, 0, "rows", 125) == "progress: 4 rows, 2 min"
    assert progress.line(4, None, "rows", 125, "x") == "progress: x: 4 rows, 2 min"


def test_throttle_holds_a_line_within_its_interval_but_never_the_last():
    clock, out = Clock(), io.StringIO()
    bar = progress.Progress(3, "guards", clock=clock, out=out)
    clock.now += 60
    bar.step()
    clock.now += 10
    bar.step()
    clock.now += 5
    bar.step()
    lines = out.getvalue().splitlines()
    assert lines == ["progress: [######--------------] 1/3 guards, 1 min, ~2 min left",
                     "progress: [####################] 3/3 guards, 1 min"], lines


def test_throttle_prints_again_once_its_interval_passed():
    clock, out = Clock(), io.StringIO()
    bar = progress.Progress(10, "rows", clock=clock, out=out)
    for _ in range(4):
        clock.now += 20
        bar.step()
    assert [l.split("] ")[1].split(",")[0] for l in out.getvalue().splitlines()] == \
        ["1/10 rows", "3/10 rows"]


def test_heartbeat_prints_elapsed_minutes_until_the_wait_ends():
    # Each reading of the clock is five minutes after the last: one beat stands for five minutes.
    ticks = iter(range(0, 10**6, 300))
    out = io.StringIO()
    with progress.Heartbeat("guava capture", every=0.05, clock=lambda: next(ticks), out=out):
        while out.getvalue().count("\n") < 2:
            time.sleep(0.01)
    count = out.getvalue().count("\n")
    time.sleep(0.15)
    lines = out.getvalue().splitlines()
    assert lines[:2] == ["progress: guava capture: 5 min", "progress: guava capture: 10 min"]
    assert len(lines) == count, "a line after the wait ended"


def test_heartbeat_is_silent_for_a_short_wait():
    out = io.StringIO()
    with progress.Heartbeat("short", every=60, out=out):
        pass
    assert out.getvalue() == ""


def test_command_line_prints_the_class_line():
    started = time.time() - 41 * 60 - 5
    printed = subprocess.run(
        [sys.executable, os.path.join(HERE, "progress.py"), "7", "13", "rows", str(started), "merge"],
        capture_output=True, text=True, check=True).stdout.strip()
    assert printed == progress.line(7, 13, "rows", 41 * 60 + 5, "merge"), printed


if __name__ == "__main__":
    failed = 0
    for name, case in sorted(globals().items()):
        if name.startswith("test_") and callable(case):
            try:
                case()
                print(f"ok   {name}")
            except AssertionError as error:
                failed += 1
                print(f"FAIL {name}: {error}")
    sys.exit(1 if failed else 0)
