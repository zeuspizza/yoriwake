"""The last full sweeps' merged results, which a new sweep is ordered, cut and shortened from.

`sweep.yml` keeps each run's merged files as its `sweep-results` artifact for 90 days. `fetch` walks
them newest first and unpacks the last `--count` into `<out>/1` (the newest), `<out>/2`, ... Only a
sweep of the default edits that planned every project qualified at its own commit counts: one of a
few projects says nothing of the others. Two at one plugin commit are one sweep, a run and the one
that completed it, and the newer holds both.

    python3 bench/last_sweeps.py fetch --repo OWNER/NAME --branch main --out last-sweeps

Every use of them is a price or an order. Nothing reads what an edit missed, and without any of them
a sweep runs in the qualification table's order with today's limits.
"""

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
ARTIFACT = "sweep-results"
SWEEPS = 2
ARMS = ("isolated", "budget")
QUALIFIED = re.compile(r"^QUALIFIED\s+(\S+)", re.M)


def _gh(*args):
    return subprocess.run(["gh", *args], capture_output=True, text=True, check=True).stdout


def kept_runs(repo, branch):
    """`[(run id, commit)]` of the runs on `branch` whose results are still kept, newest first."""
    listed = json.loads(_gh("api", f"repos/{repo}/actions/artifacts?name={ARTIFACT}&per_page=100"))
    runs = {}
    for artifact in sorted(listed.get("artifacts") or [], key=lambda a: a["created_at"], reverse=True):
        run = artifact.get("workflow_run") or {}
        if not artifact.get("expired") and run.get("head_branch") == branch:
            runs.setdefault(run["id"], run["head_sha"])
    return list(runs.items())


def qualified_at(commit):
    """The projects qualified at a commit of this checkout, or None where git does not know it."""
    shown = subprocess.run(["git", "-C", os.path.dirname(HERE), "show",
                            f"{commit}:bench/qualification.txt"], capture_output=True, text=True)
    return set(QUALIFIED.findall(shown.stdout)) if shown.returncode == 0 else None


def covers_every_project(sweep, qualified):
    """Whether a `sweep.json` is a full sweep that planned every project of `qualified`."""
    planned = set(sweep.get("projects") or []) | set(sweep.get("missing") or {})
    return sweep.get("arm") == "full" and bool(qualified) and qualified <= planned


def fetch(repo, branch, out, count=SWEEPS):
    """The run ids whose results now lie in `out`, newest first."""
    os.makedirs(out, exist_ok=True)
    found, commits = [], set()
    for run_id, commit in kept_runs(repo, branch):
        if len(found) == count:
            break
        with tempfile.TemporaryDirectory() as scratch:
            try:
                _gh("run", "download", str(run_id), "--repo", repo, "--name", ARTIFACT, "--dir", scratch)
                with open(os.path.join(scratch, "sweep.json"), encoding="utf-8") as handle:
                    sweep = json.load(handle)
            except (subprocess.CalledProcessError, OSError, ValueError) as error:
                print(f"run {run_id}: its results could not be read ({type(error).__name__})")
                continue
            measured = set(sweep.get("plugin_commits") or [])
            if not covers_every_project(sweep, qualified_at(commit)) or measured & commits:
                continue
            commits |= measured
            found.append(run_id)
            shutil.copytree(scratch, os.path.join(out, str(len(found))))
    return found


def load(directory, name, back=1, arm=None):
    """A project's merged results from the last sweep but `back - 1` under `directory`, or None."""
    return read(os.path.join(directory or "", str(back), f"{name}{f'.{arm}' if arm else ''}.json"))


def read(path):
    """A results file, or None where there is none to read."""
    try:
        with open(path, encoding="utf-8") as handle:
            data = json.load(handle)
    except (OSError, ValueError):
        return None
    return data if isinstance(data, dict) else None


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)
    get = sub.add_parser("fetch")
    get.add_argument("--repo", required=True)
    get.add_argument("--branch", required=True)
    get.add_argument("--out", required=True)
    get.add_argument("--count", type=int, default=SWEEPS)
    args = parser.parse_args(argv)
    try:
        found = fetch(args.repo, args.branch, args.out, args.count)
    except (subprocess.CalledProcessError, OSError, ValueError, KeyError) as error:
        said = (getattr(error, "stderr", None) or str(error)).strip().splitlines()
        print(f"::warning::the last sweeps' results could not be listed ({said[-1] if said else error})")
        found = []
    print(f"last full sweeps: {', '.join(map(str, found)) or 'none kept'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
