"""Fails a workflow run whose jobs left a warning that `recorded-warnings.txt` does not name.

actionlint reads only the workflow files; a deprecated runtime, a cache-save conflict or an artifact
that matched no file shows only when a job runs, as a warning annotation on its check run. The last
job of `verify.yml` calls this after the others ended, so a new warning turns the run red instead of
waiting in a list nobody opens. A warning that stays on purpose is recorded with its reason, one per
line: job name pattern | message pattern | reason (both `fnmatch` patterns).

    python .github/run_warnings.py <repository> <run id>
"""

import fnmatch
import json
import os
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
RECORDED = os.path.join(HERE, "recorded-warnings.txt")


def recorded_warnings(text):
    """(job pattern, message pattern, reason) per line of `recorded-warnings.txt`."""
    entries = []
    for line in text.splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        parts = [part.strip() for part in line.split("|")]
        if len(parts) != 3 or not all(parts):
            raise SystemExit(f"recorded-warnings.txt: expected 'job | message | reason', got {line!r}")
        entries.append(tuple(parts))
    return entries


def unrecorded(warnings, recorded):
    """The (job, message) pairs no recorded entry matches; a message is matched on its one line."""
    left = []
    for job, message in warnings:
        flat = " ".join(message.split())
        if not any(fnmatch.fnmatchcase(job, job_pattern) and fnmatch.fnmatchcase(flat, message_pattern)
                   for job_pattern, message_pattern, _ in recorded):
            left.append((job, flat))
    return left


def _gh(path):
    out = subprocess.run(["gh", "api", "--paginate", "--slurp", path], check=True, capture_output=True, text=True)
    return [item for page in json.loads(out.stdout) for item in (page.get("jobs", []) if isinstance(page, dict) else page)]


def main(argv=None):
    repository, run = sys.argv[1:] if argv is None else argv
    with open(RECORDED, encoding="utf-8") as handle:
        recorded = recorded_warnings(handle.read())
    warnings = []
    for job in _gh(f"repos/{repository}/actions/runs/{run}/jobs?filter=latest&per_page=100"):
        if job["status"] != "completed":
            continue
        for annotation in _gh(f"repos/{repository}/check-runs/{job['id']}/annotations?per_page=100"):
            if annotation["annotation_level"] == "warning":
                warnings.append((job["name"], annotation["message"]))
    left = unrecorded(warnings, recorded)
    for job, message in left:
        print(f"::error title=unrecorded warning::{job}: {message}")
    print(f"{len(warnings)} warning(s), {len(left)} not in .github/recorded-warnings.txt")
    return 1 if left else 0


if __name__ == "__main__":
    sys.exit(main())
