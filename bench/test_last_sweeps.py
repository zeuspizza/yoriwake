"""Tests for `last_sweeps.py`: which kept sweeps a new one may be ordered, cut and shortened from.

Cases return a count of failed checks; one `test_*` entry point asserts.

    python3 bench/test_last_sweeps.py
"""

import contextlib
import io
import json
import os
import subprocess
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import last_sweeps  # noqa: E402


def fail(message):
    print(f"  FAIL: {message}")
    return 1


def _fetch(runs, qualified=("a", "b"), listing=None):
    """`main fetch` over `runs`, `[(id, branch, expired, sweep.json or None where it cannot be read)]`
    in the order they were kept: what it printed and the files left, by sweep."""
    real = last_sweeps._gh, last_sweeps.qualified_at

    def gh(*args):
        if args[0] == "api":
            if listing is not None:
                raise subprocess.CalledProcessError(1, "gh", stderr=listing)
            return json.dumps({"artifacts": [
                {"created_at": f"2026-12-{n:02}", "expired": expired,
                 "workflow_run": {"id": run, "head_branch": branch, "head_sha": f"sha{run}"}}
                for n, (run, branch, expired, _) in enumerate(runs, 1)]})
        run, out = int(args[2]), args[args.index("--dir") + 1]
        sweep = next(kept for listed, _, _, kept in runs if listed == run)
        if sweep is None:
            raise subprocess.CalledProcessError(1, "gh", stderr="gone")
        for name, data in (("sweep.json", sweep), ("a.json", {"run": run})):
            with open(os.path.join(out, name), "w", encoding="utf-8") as handle:
                json.dump(data, handle)
        return ""

    last_sweeps._gh = gh
    last_sweeps.qualified_at = lambda commit: qualified and set(qualified)
    try:
        with tempfile.TemporaryDirectory() as root:
            out = os.path.join(root, "out")
            with contextlib.redirect_stdout(io.StringIO()) as said:
                code = last_sweeps.main(["fetch", "--repo", "o/r", "--branch", "main", "--out", out])
            kept = [(last_sweeps.load(out, "a", back) or {}).get("run") for back in (1, 2, 3)]
            if code or not os.path.isdir(out):
                raise AssertionError(f"exit {code}, {os.listdir(root)}")
            return said.getvalue(), kept
    finally:
        last_sweeps._gh, last_sweeps.qualified_at = real


def _sweep(commit, projects=("a", "b", "fixture"), missing=None, arm="full"):
    return {"arm": arm, "projects": list(projects), "missing": missing or {},
            "plugin_commits": [commit]}


def case_the_two_newest_full_sweeps_are_kept_and_no_other():
    failures = 0
    runs = [(1, "main", False, _sweep("c1")), (2, "main", False, _sweep("c2")),
            (3, "main", False, _sweep("c3", missing={"b": "its record job failed"}, projects=["a"])),
            (4, "main", False, _sweep("c4", projects=["a"])),            # a few projects
            (5, "main", False, _sweep("c5", arm="reduced")), (6, "topic", False, _sweep("c6")),
            (7, "main", True, _sweep("c7")), (8, "main", False, None)]   # expired, unreadable
    said, kept = _fetch(runs)
    if kept != [3, 2, None] or "last full sweeps: 3, 2" not in said:
        failures += fail(f"the last full sweeps: {kept}, {said}")
    # A sweep and the run that completed it are one: the newer holds both.
    said, kept = _fetch([(1, "main", False, _sweep("c1")), (2, "main", False, _sweep("c2", missing={"b": "x"})),
                         (3, "main", False, _sweep("c2"))])
    if kept != [3, 1, None]:
        failures += fail(f"a completed sweep: {kept}, {said}")
    return failures


def case_nothing_kept_is_no_error():
    failures = 0
    for said, kept in (_fetch([]), _fetch([(1, "main", False, _sweep("c1"))], qualified=None),
                       _fetch([], listing="HTTP 502")):
        if kept != [None] * 3 or "none kept" not in said:
            failures += fail(f"no sweep to go by: {kept}, {said}")
    if "::warning::" not in _fetch([], listing="HTTP 502")[0]:
        failures += fail("a listing that failed is not said")
    if last_sweeps.load(None, "a") is not None:
        failures += fail("no directory held a file")
    with tempfile.TemporaryDirectory() as root:
        path = os.path.join(root, "a.json")
        with open(path, "w", encoding="utf-8") as handle:
            handle.write("[]")
        if last_sweeps.read(path) is not None:
            failures += fail("a file of another shape was read as results")
    return failures


def case_the_qualified_projects_are_read_at_the_sweeps_own_commit():
    now = last_sweeps.qualified_at("HEAD")
    if not now or "kafka" not in now or last_sweeps.qualified_at("0" * 40) is not None:
        return fail(f"qualified at HEAD: {now}")
    return 0


def test_last_sweeps():
    failures = 0
    for name, case in sorted(globals().items()):
        if name.startswith("case_"):
            print(name)
            failures += case()
    assert failures == 0, f"{failures} check(s) failed"


if __name__ == "__main__":
    test_last_sweeps()
    print("ok")
