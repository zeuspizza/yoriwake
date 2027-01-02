"""Writes one summary of a workflow run: each job's result, the tests or guards each suite ran, and
what failed.

A run of many jobs otherwise leaves a reader to open each one to learn what ran and what broke. The
last job of `verify.yml`, `guards.yml` and `matrix.yml` calls this with three things:

- the run's job results: the `needs` context as JSON, in the `NEEDS` environment variable;
- the workflow file, for each job's name and the order to list them in;
- a directory of the run's downloaded artifacts, one directory per artifact, each read by content:
  an XML file whose root is a `testsuite` is JUnit results, a JSON file with a `guards` list is a
  guard shard's results (`prove_guards.py --results`).

An artifact named `...-<index>-of-<count>` is one shard of the suite its name starts with; a suite
whose shards left no results says so. A `guards-joined` artifact holds every guard shard of a run
that kept some from an earlier run: it is read in place of the shards themselves, and the summary
names the run each shard's results came from. A `reused` output of the `changes` job (a push to
main of verify.yml) is a line of its own. The summary reports and never judges: it exits 0
whatever the run's result, and a file it cannot read is a line in the summary, so a red run gets no second red
job. It is appended to `$GITHUB_STEP_SUMMARY`, or printed when that is unset:

    NEEDS="$(cat needs.json)" python .github/run_summary.py <workflow.yml> <artifacts-dir>

On a run's second attempt and later, `--repeats list` also names each test that failed in an earlier
attempt and passed in this one, and each job that failed without such a test: a green repeat would
otherwise hide them. `--repeats warn` leaves a warning for each too, which a release's check of the
run's warnings (`run_warnings.py`) does not pass over. Both ask GitHub for the run's jobs and its
older artifacts, with `gh`, a GH_TOKEN with `actions: read`, and the run's own GITHUB_* variables.
"""

import argparse
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ElementTree
import zipfile

SHARD = re.compile(r"^(.+)-(\d+)-of-(\d+)$")
# Every guard shard of the run, its own and those it kept, and the kept ones alone.
JOINED, REUSED = "guards-joined", "guards-reused"
EXPRESSION = re.compile(r"\$\{\{.*?\}\}")
# Enough to name what broke; the rest is a click away in the run.
DETAIL_LINES = 20
MESSAGE_LENGTH = 160
# The artifact a job's test results are in, by the job's name; test_ci.py keeps it to the workflows'
# own names. The unit jobs upload theirs only when they fail, but for the one on Windows.
RESULTS_OF = (
    (r"(\w+) / Gradle ([\d.]+) / JDK (\d+) / shard (\d+) of (\d+)", r"cell-\1-\2-\3-\4-of-\5"),
    (r"unit suites on (\w+)", r"test-results-\1-unit"),
    (r"functional on Gradle 8\.14 \(shard (\d+)/(\d+)\)", r"functional-linux-functionalTest-\1-of-\2"),
    (r"functional on Gradle 9 \(shard (\d+)/(\d+)\)", r"functional-linux-functionalTestGradle9-\1-of-\2"),
    (r"functional on Maven \(shard (\d+)/(\d+)\)", r"functional-maven-functionalTest-\1-of-\2"),
    (r"unit and agent suites \(build\)", "test-results-linux-unit"),
    (r"unit and agent suites on windows", "test-results-windows-unit"),
)
# The steps of a job that fail only because another job did: that one is named, not this one.
GATES = ("every job succeeded", "every shard succeeded", "the unit and agent suites succeeded")
# The step that compares the cells: it fails for a job that left nothing too, and then that job is named.
COMPARES = "check every cell"
PASSED = ("success", "skipped", "neutral")
# GitHub keeps ten warnings of a step: nine named, and one for the rest.
WARNINGS = 9


def workflow_jobs(text):
    """The workflow's name and its jobs as (id, name) in file order; a matrix expression is `*`."""
    title = re.search(r"^name:\s*(.+?)\s*$", text, re.M)
    jobs = []
    section = text.split("\njobs:\n", 1)[1] if "\njobs:\n" in text else ""
    for block in re.split(r"\n(?=  [\w-]+:\s*\n)", "\n" + section):
        header = re.match(r"\n?  ([\w-]+):\s*\n", block)
        if not header:
            continue
        named = re.search(r"^    name:\s*(.+?)\s*$", block, re.M)
        name = EXPRESSION.sub("*", named.group(1).strip("'\"")) if named else header.group(1)
        jobs.append((header.group(1), name))
    return (title.group(1).strip("'\"") if title else "workflow"), jobs


def first_line(text):
    line = (text or "").strip().split("\n", 1)[0].strip()
    return line if len(line) <= MESSAGE_LENGTH else line[:MESSAGE_LENGTH - 3] + "..."


def read_junit(root, suite, found):
    """Adds a JUnit file's cases to `found[suite]`; returns its failing cases as lines."""
    failing = []
    for element in root.iter("testsuite"):
        for case in element.iter("testcase"):
            found["tests"] += 1
            problem = case.find("failure")
            problem = problem if problem is not None else case.find("error")
            if problem is not None:
                found["failed"] += 1
                name = (case.get("classname") or "").rsplit(".", 1)[-1] + "." + (case.get("name") or "")
                message = first_line(problem.get("message") or problem.text)
                failing.append(f"{suite}: {name}" + (f": {message}" if message else ""))
            elif case.find("skipped") is not None:
                found["skipped"] += 1
    return failing


def read_artifacts(directory):
    """Per suite its shards and counts, per guard results file its outcomes, and the detail lines:
    files not read, shards that left no results, failing cases, guards that did not fire."""
    suites, guards, unread, failing, sources = {}, {}, [], [], {}
    entries = sorted(os.listdir(directory)) if os.path.isdir(directory) else []
    paths = {entry: os.path.join(directory, entry) for entry in entries if entry != REUSED}
    joined = os.path.join(directory, JOINED)
    if os.path.isdir(joined):
        # The joined shards stand in for the run's own, which they include.
        paths = {entry: path for entry, path in paths.items()
                 if entry != JOINED and not (SHARD.match(entry) and SHARD.match(entry).group(1) == "guards-every")}
        for entry in sorted(os.listdir(joined)):
            paths[entry] = os.path.join(joined, entry)
            try:
                with open(os.path.join(joined, entry, "source.json"), encoding="utf-8") as handle:
                    sources[entry] = json.load(handle).get("run")
            except (OSError, ValueError, AttributeError):
                sources[entry] = None
    for entry, path in sorted(paths.items()):
        if not os.path.isdir(path):
            continue
        match = SHARD.match(entry)
        group, index, count = (match.group(1), int(match.group(2)), int(match.group(3))) if match else (entry, 1, 1)
        for dirpath, _, filenames in sorted(os.walk(path)):
            for filename in sorted(filenames):
                file = os.path.join(dirpath, filename)
                where = os.path.relpath(file, directory)
                if filename.endswith(".xml"):
                    try:
                        root = ElementTree.parse(file).getroot()
                    except (ElementTree.ParseError, OSError) as error:
                        unread.append(f"{where}: not read ({error})")
                        continue
                    if root.tag not in ("testsuite", "testsuites"):
                        continue
                    suite = suites.setdefault(group, {"count": count, "shards": set(),
                                                      "tests": 0, "failed": 0, "skipped": 0})
                    suite["shards"].add(index)
                    failing += read_junit(root, group, suite)
                elif filename.endswith(".json"):
                    try:
                        with open(file, encoding="utf-8") as handle:
                            result = json.load(handle)
                    except (ValueError, OSError) as error:
                        unread.append(f"{where}: not read ({error})")
                        continue
                    if not isinstance(result, dict) or not isinstance(result.get("guards"), list):
                        continue
                    key = f"{group}: {os.path.splitext(filename)[0]}"
                    selection = guards.setdefault(key, {"count": count, "shards": set(), "suites": {}})
                    selection["shards"].add(index)
                    if result.get("refused"):
                        failing.append(f"{key}, shard {index}/{count} refused: {first_line(str(result['refused']))}")
                    for guard in result["guards"]:
                        counts = selection["suites"].setdefault(guard.get("suite") or "?", {"fired": 0, "other": 0})
                        if guard.get("outcome") == "fired":
                            counts["fired"] += 1
                        else:
                            counts["other"] += 1
                            detail = first_line(guard.get("detail"))
                            failing.append(f"{key}, shard {index}/{count}: {guard.get('label')}: "
                                           f"{guard.get('outcome')}" + (f" ({detail})" if detail else ""))
    missing = []
    for name, found in list(suites.items()) + list(guards.items()):
        for index in range(1, found["count"] + 1):
            if index not in found["shards"]:
                missing.append(f"{name}: shard {index} of {found['count']} left no results")
    return suites, guards, unread + missing + failing, sources


def api(path, key):
    """What GitHub has under `path`: every page's `key` list joined, or the answer itself in a list
    when `key` is None."""
    found = subprocess.run(["gh", "api", "--paginate", "--slurp", path], check=True, capture_output=True,
                           encoding="utf-8")
    pages = json.loads(found.stdout)
    return pages if key is None else [item for page in pages for item in page[key]]


def fetch(repository, artifact, directory):
    """Unpacks an artifact by its id: a download by name gives only the newest."""
    packed = subprocess.run(["gh", "api", f"repos/{repository}/actions/artifacts/{artifact['id']}/zip"], check=True,
                            capture_output=True)
    with zipfile.ZipFile(io.BytesIO(packed.stdout)) as archive:
        archive.extractall(directory)


def oldest_first(artifacts):
    return sorted(artifacts, key=lambda artifact: (artifact["created_at"], artifact["id"]))


def results_artifact(job_name):
    """The name of the artifact with the job's test results, or None."""
    for pattern, name in RESULTS_OF:
        found = re.fullmatch(pattern, job_name)
        if found:
            return found.expand(name)
    return None


def failed_step(job):
    return next((step["name"] for step in job.get("steps") or [] if step["conclusion"] not in PASSED), None)


def only_reports(job, jobs):
    """Whether a job failed because another of `jobs`, its attempt's, did."""
    step = failed_step(job)
    return step in GATES or step == COMPARES and any(
        other["name"] != job["name"] and (other["conclusion"] or "success") not in PASSED for other in jobs)


def case_statuses(directory):
    """Each test case under `directory` as {(class, name): passed, failed or skipped}, and a file cut
    short, as by a job that was stopped, as {("", file): unread}."""
    statuses = {}
    for dirpath, _, filenames in os.walk(directory):
        for filename in sorted(filenames):
            if not filename.endswith(".xml"):
                continue
            try:
                root = ElementTree.parse(os.path.join(dirpath, filename)).getroot()
            except ElementTree.ParseError:
                statuses["", filename] = "unread"
                continue
            for case in root.iter("testcase"):
                test = (case.get("classname") or "", case.get("name") or "")
                if case.find("failure") is not None or case.find("error") is not None:
                    statuses[test] = "failed"
                else:
                    statuses.setdefault(test, "skipped" if case.find("skipped") is not None else "passed")
    return statuses


def repeats(attempts, artifacts, statuses):
    """What a repeat made green, as lines: each test that failed in an earlier attempt and did not in
    the newest one, and each job that failed without such a test and then passed.

    `attempts` is each attempt's jobs, oldest first; an attempt lists the jobs it did not repeat too,
    with their first times. `artifacts` is the run's, oldest first, and `statuses` reads one
    (`case_statuses`), None when it has expired. An artifact is of the attempt of its job in whose
    time it was made."""
    ran = {}
    for number, jobs in enumerate(attempts, 1):
        for job in jobs:
            times = ran.setdefault(job["name"], [])
            if not times or times[-1][1]["started_at"] != job["started_at"]:
                times.append((number, job))
    lines = []
    for name, times in ran.items():
        number, last = times[-1]
        suite = results_artifact(name)

        def results(job):
            made = [artifact for artifact in artifacts if artifact["name"] == suite
                    and job["started_at"] <= artifact["created_at"] <= (job["completed_at"] or "~")]
            return made[-1] if made else None

        failed = {}
        for earlier, job in times[:-1]:
            # A job nothing ran of has nothing to name: no machine took it.
            if job["conclusion"] in PASSED or not job.get("steps"):
                continue
            if only_reports(job, attempts[earlier - 1]):
                continue
            step = failed_step(job)
            left = results(job)
            found = statuses(left) if left else {}
            if found is None:
                lines.append(f"{name} ended as {job['conclusion']} in attempt {earlier}, whose results have expired: "
                             "what failed there is not known")
                continue
            tests = [test for test, status in found.items() if status == "failed"]
            for test in tests:
                failed.setdefault(test, []).append(str(earlier))
            # A job that was stopped, or left a file cut short, had more wrong than the tests that failed.
            more = job["conclusion"] != "failure" or "unread" in found.values()
            if (more or not tests) and last["conclusion"] == "success":
                left_behind = "left no test results, so what failed there is not known" if not found else \
                    "has more wrong than the failed tests in its results" if tests else "has no failed test in its results"
                lines.append(f"{name} ended as {job['conclusion']} in attempt {earlier}"
                             + (f", in the step '{step}'" if step else "")
                             + f", {left_behind}, and passed in attempt {number}: {job['html_url']}")
        newest = results(last) if failed else None
        now = (statuses(newest) if newest else None) or {}
        for test, when in failed.items():
            # Without results of its own, a green job passed all of it: some upload them only when they fail.
            status = now.get(test, "missing") if newest else "passed" if last["conclusion"] == "success" else "failed"
            if status == "failed":
                continue
            test = test[0].rsplit(".", 1)[-1] + "." + test[1]
            lines.append(f"{suite}: {test} failed in attempt{'s' if len(when) > 1 else ''} {' and '.join(when)} and "
                         + ("passed" if status == "passed" else f"is {status}") + f" in attempt {number}")
    return lines


def repeats_of(repository, run, attempt):
    """`repeats` of a run on GitHub, at its attempt `attempt`. What cannot be read is a line, not an
    error: the summary gates nothing."""
    try:
        attempts = [api(f"repos/{repository}/actions/runs/{run}/attempts/{number}/jobs?per_page=100", "jobs")
                    for number in range(1, attempt + 1)]
        artifacts = oldest_first(api(f"repos/{repository}/actions/runs/{run}/artifacts?per_page=100", "artifacts"))

        def statuses(artifact):
            if artifact.get("expired"):
                return None
            with tempfile.TemporaryDirectory() as directory:
                fetch(repository, artifact, directory)
                return case_statuses(directory)

        return repeats(attempts, artifacts, statuses)
    except (OSError, subprocess.CalledProcessError, ValueError, KeyError, TypeError, zipfile.BadZipFile) as error:
        said = (getattr(error, "stderr", None) or b"")
        said = said.decode("utf-8", errors="replace") if isinstance(said, bytes) else said
        return [f"what failed before attempt {attempt} could not be read: {first_line(said) or repr(error)}"]


def warnings_of(lines):
    """The workflow commands that leave `lines` as warnings of the job. A test's name is free text, so
    it may not end its command or start another."""
    shown = lines if len(lines) <= WARNINGS + 1 else \
        lines[:WARNINGS] + [f"{len(lines) - WARNINGS} more passed only on a repeat: the run's summary names them"]
    return ["::warning title=passed on a repeat::" + line.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
            for line in shown]


def cell(text):
    """Table-safe: a message is the test's own text, so it may hold markup or a pipe."""
    return str(text).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("|", "\\|")


def overall(results):
    for result in ("failure", "cancelled"):
        if result in results:
            return result
    return "success"


def summary(workflow_text, needs, artifacts, run_url=None, repeated=()):
    """The run's summary as Markdown."""
    title, jobs = workflow_jobs(workflow_text)
    names = dict(jobs)
    order = [job for job, _ in jobs if job in needs] + sorted(job for job in needs if job not in names)
    results = {job: (needs[job] or {}).get("result", "unknown") for job in order}
    suites, guards, detail, sources = read_artifacts(artifacts)

    lines = [f"## {cell(title)}: {overall(results.values())}", ""]
    if run_url:
        lines += [f"[The run]({run_url})", ""]
    # verify.yml's push to main: the pull request run it took job groups from, or why none.
    reused = (((needs.get("changes") or {}).get("outputs") or {}).get("reused") or "").strip()
    if reused:
        lines += [cell(reused), ""]
    lines += ["| job | result |", "| --- | --- |"]
    lines += [f"| {cell(names.get(job, job))} | {results[job]} |" for job in order]
    lines.append("")
    if suites:
        lines += ["| suite | shards | tests | failed | skipped |", "| --- | --- | --- | --- | --- |"]
        for name, found in suites.items():
            lines.append(f"| {cell(name)} | {len(found['shards'])}/{found['count']} | {found['tests']} "
                         f"| {found['failed']} | {found['skipped']} |")
        lines.append("")
    if guards:
        lines += ["| guards | suite | shards | fired | did not fire |", "| --- | --- | --- | --- | --- |"]
        for name, found in guards.items():
            shards = f"{len(found['shards'])}/{found['count']}"
            for suite, counts in sorted(found["suites"].items()) or [("none selected", {"fired": 0, "other": 0})]:
                lines.append(f"| {cell(name)} | {cell(suite)} | {shards} | {counts['fired']} | {counts['other']} |")
        lines.append("")
    if len(set(sources.values())) > 1:
        lines += ["| guard shard | results from run |", "| --- | --- |"]
        lines += [f"| {cell(entry)} | {cell(run if run is not None else 'unknown')} |"
                  for entry, run in sorted(sources.items())]
        lines.append("")
    if not suites and not guards:
        lines += ["No test or guard results among the run's artifacts.", ""]

    if repeated:
        lines += ["### Not green at the first attempt", ""]
        lines += [f"- {cell(' '.join(line.split()))}" for line in repeated]
        lines.append("")
    failed_jobs = [job for job in order if results[job] in ("failure", "cancelled")]
    if failed_jobs or detail:
        lines += ["### What failed", ""]
        lines += [f"- job {cell(names.get(job, job))}: {results[job]}" for job in failed_jobs]
        lines += [f"- {cell(line)}" for line in detail[:DETAIL_LINES]]
        if len(detail) > DETAIL_LINES:
            lines.append(f"- and {len(detail) - DETAIL_LINES} more")
        lines.append("")
    return "\n".join(lines)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("workflow", help="the workflow file the run is of")
    parser.add_argument("artifacts", help="a directory of the run's downloaded artifacts")
    parser.add_argument("--repeats", choices=("list", "warn"),
                        help="from the second attempt on, name what failed in an earlier one and passed now")
    args = parser.parse_args(argv)
    with open(args.workflow, encoding="utf-8") as handle:
        text = handle.read()
    needs = json.loads(os.environ.get("NEEDS") or "{}")
    server, repository, run = (os.environ.get(name) for name in
                               ("GITHUB_SERVER_URL", "GITHUB_REPOSITORY", "GITHUB_RUN_ID"))
    run_url = f"{server}/{repository}/actions/runs/{run}" if server and repository and run else None
    attempt = int(os.environ.get("GITHUB_RUN_ATTEMPT") or 1)
    repeated = repeats_of(repository, run, attempt) if args.repeats and attempt > 1 else []
    if args.repeats == "warn":
        for line in warnings_of(repeated):
            print(line)
    markdown = summary(text, needs, args.artifacts, run_url, repeated)
    target = os.environ.get("GITHUB_STEP_SUMMARY")
    if target:
        with open(target, "a", encoding="utf-8") as handle:
            handle.write(markdown + "\n")
    else:
        print(markdown)
    return 0


if __name__ == "__main__":
    sys.exit(main())
