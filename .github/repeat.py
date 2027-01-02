"""Runs a finished run's failed jobs again when one of them never got a runner, until none lacks one.

    python3 .github/repeat.py <run id> <attempt>

GitHub ends a job no runner took as `cancelled`, without a step, and the run as `failure`. Nothing of
it was tested, so it is started again, up to the sixth attempt. "Re-run failed jobs" repeats every
failed job, so each one that failed for another cause is first named in a warning, with its failed
step and the link to that attempt.

It waits for the repeated run and asks again, because the end of a run that GITHUB_TOKEN repeated may
not start `repeat.yml`. If it does, that job waits for this one (the concurrency group) and finds
the attempt judged.

Needs `gh` and a GH_TOKEN with `actions: write` and `checks: read`, and GITHUB_REPOSITORY.
"""

import os
import subprocess
import sys
import time

from run_summary import PASSED, WARNINGS, api, failed_step, only_reports

MAX_ATTEMPTS = 6
NO_RUNNER = "not acquired by Runner"
# Under the job's own limit, so the end of the wait is said and not cut off.
WAIT_MINUTES = 345
POLL_SECONDS = 300


def never_started(job):
    return job["conclusion"] == "cancelled" and not job.get("runner_id") and not job.get("steps")


def decide(run, jobs, annotations):
    """Whether to repeat, and the jobs that failed for another cause than a missing runner.

    `annotations` holds the messages of each job that never started, by the job's id. A run a person
    cancelled has jobs without a runner too, but its own conclusion is `cancelled`. A job that failed
    only because another did is not named."""
    if run["conclusion"] != "failure" or run["run_attempt"] >= MAX_ATTEMPTS:
        return False, []
    without_runner = [job["id"] for job in jobs if never_started(job)
                      and any(NO_RUNNER in message for message in annotations.get(job["id"], ()))]
    if not without_runner:
        return False, []
    return True, [job for job in jobs if job["conclusion"] not in PASSED and job["id"] not in without_runner
                  and not only_reports(job, jobs)]


def describe(job):
    step = failed_step(job)
    where = f"in the step '{step}'" if step else "without a failed step"
    return f"{job['name']} ended as {job['conclusion']} {where} and is repeated too: {job['html_url']}"


def warn(message):
    # A job's name comes from the run's own workflow file, so it must not start a new command.
    escaped = message.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
    print(f"::warning title=repeat::{escaped}", flush=True)


def name_others(jobs):
    """Writes down the failures a repeat is about to replace: each on the job's page, and as warnings,
    of which GitHub keeps ten for a step."""
    lines = [describe(job) for job in jobs]
    for line in lines if len(lines) <= WARNINGS + 1 else lines[:WARNINGS]:
        warn(line)
    if len(lines) > WARNINGS + 1:
        warn(f"{len(lines) - WARNINGS} more failed jobs are repeated too: this job's summary names them")
    target = os.environ.get("GITHUB_STEP_SUMMARY")
    if target and lines:
        with open(target, "a", encoding="utf-8") as handle:
            handle.writelines(f"- {' '.join(line.split())}\n" for line in lines)


def rerun(path):
    subprocess.run(["gh", "api", "--method", "POST", f"{path}/rerun-failed-jobs", "--silent"], check=True,
                   capture_output=True, encoding="utf-8")


def patiently(ask, until):
    """What `ask` answers, asked again while GitHub does not; None when `until` comes first."""
    while True:
        try:
            return ask()
        except (subprocess.CalledProcessError, ValueError) as error:
            print(f"not read, asked again: {(getattr(error, 'stderr', None) or str(error)).strip()}", flush=True)
        if time.monotonic() >= until:
            return None
        time.sleep(POLL_SECONDS)


def repeated(path, attempt, until):
    """Whether the run has an attempt after `attempt`, which this starts unless a person did first."""
    for _ in range(3):
        try:
            rerun(path)
            return True
        except subprocess.CalledProcessError as error:
            print(f"not repeated: {(error.stderr or str(error)).strip()}", flush=True)
        time.sleep(POLL_SECONDS)
        now = patiently(lambda: api(path, None), until)
        if now and now[0]["run_attempt"] > attempt:
            return True
    return False


def next_end(path, attempt, until):
    """The run once an attempt after `attempt` has ended; None when `until` comes first."""
    while time.monotonic() < until:
        time.sleep(POLL_SECONDS)
        found = patiently(lambda: api(path, None), until)
        if found and found[0]["run_attempt"] > attempt and found[0]["status"] == "completed":
            return found[0]
    return None


def job_annotations(repository, job):
    pages = api(f"{repository}/check-runs/{job['id']}/annotations?per_page=100", None)
    return [note["message"] for page in pages for note in page]


def attempt_of(repository, path, attempt):
    """An attempt's jobs, and the annotations of those that never started, by the job's id."""
    jobs = api(f"{path}/attempts/{attempt}/jobs?per_page=100", "jobs")
    return jobs, {job["id"]: job_annotations(repository, job) for job in jobs if never_started(job)}


def main(run_id, attempt):
    repository = f"repos/{os.environ['GITHUB_REPOSITORY']}"
    path = f"{repository}/actions/runs/{run_id}"
    link = f"{os.environ.get('GITHUB_SERVER_URL', 'https://github.com')}/{os.environ['GITHUB_REPOSITORY']}/actions/runs/{run_id}"
    until = time.monotonic() + WAIT_MINUTES * 60
    attempt = int(attempt)
    found = patiently(lambda: api(path, None), until)
    if found and (found[0]["status"] != "completed" or found[0]["run_attempt"] != attempt):
        print(f"attempt {attempt} was already repeated")
        return 0
    run = found[0] if found else None
    while run is not None:
        attempt = run["run_attempt"]
        read = patiently(lambda: attempt_of(repository, path, attempt), until)
        if read is None:
            break
        repeat, others = decide(run, *read)
        if not repeat:
            print(f"attempt {attempt} is not repeated: it passed, it is the last one, or no job lacked a runner")
            return 0
        name_others(others)
        if not repeated(path, attempt, until):
            warn(f"GitHub did not repeat attempt {attempt}: re-run its failed jobs by hand: {link}")
            return 0
        print(f"attempt {attempt} had a job without a runner: its failed jobs are repeated", flush=True)
        run = next_end(path, attempt, until)
    warn(f"the run did not end, or GitHub did not answer, in time to be judged here: if a job lacks a runner "
         f"again, re-run the failed jobs by hand: {link}")
    return 0


if __name__ == "__main__":
    sys.exit(main(*sys.argv[1:]))
