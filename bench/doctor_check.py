"""Whether `yoriwakeDoctor` says of a project what its recording then saw.

The doctor reads a build's configuration and its test runtime classpath before any test runs. A
sweep's record job has just recorded the same task, so its map holds the answers:

- **framework** and **engines**: the doctor's framework line and the JUnit Platform engines it
  names, against the engines in the test ids of the map's `positions.tsv`;
- **parallelism**: its in-JVM parallelism line against the `parallelism` in the map's `task-facts`,
  since a map holds no sign of it otherwise;
- **natives**: the native libraries it lists against the causes in the recording's
  `capture_touch_all_reasons`. A native cause with no library listed is a disagreement. A listed
  library nothing loaded is not: the doctor says it may widen selection, never that it does.

Each is `agree`, `disagree` or `not-compared`, with why. A loaded file no listed library is named
like is a note for a reader, not a disagreement: a loader may extract its library under any name.
It reports and never judges: a disagreement, a doctor that failed or a project without a file ends
neither form with an error.

    python3 bench/doctor_check.py bench/projects/okio.toml --out DIR
    python3 bench/doctor_check.py --merge art --planned okio moshi --out doctor-check.json

The first form runs after `run.py` has recorded the project, in the same checkout. It asks the
measured task's own doctor (`yoriwakeDoctor<Task>`; on Maven the `doctor` goal on the measured
module and those it needs), not the project's `yoriwakeDoctor`, which would build every test task
beside it, and runs no test. It writes `check.json`, the doctor's `doctor.json` and the build's
`doctor.log` to DIR. The second compares the files found as `DIR/<project>/doctor/check.json`, where
the sweep's merge keeps each project's beside its rows, a completed run's included.
"""

import argparse
import json
import os
import re
import shutil
import sys
import tarfile
import tomllib
from collections import Counter

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import sweep_data  # noqa: E402
from process import STALLED  # noqa: E402

SCHEMA = "doctor-check/v1"
CHECK_FILE = "check.json"
DOCTOR_FILE = "doctor.json"
LOG_FILE = "doctor.log"
# One project's doctor is a configuration, at most the compile its test task needs and a classpath
# scan; its one build, never rerun, is stopped past this and reported as out of time.
TIMEOUT_SECONDS = 300
# What the check may cost over a whole sweep, said on the page beside what it did cost.
BUDGET_RUNNER_HOURS = 0.5

AGREE, DISAGREE, NOT_COMPARED = "agree", "disagree", "not-compared"
CHECKS = ("framework", "engines", "parallelism", "natives")

PLATFORM = "junit-platform"
# The engine id the agent gives a test it saw off the JUnit Platform, by the doctor's framework.
OFF_PLATFORM = {"JUnit 4, off the Platform": "junit4", "TestNG": "testng"}

# The doctor's wording (core's Doctor.kt and AuditCompute.kt), which test_doctor_check.py holds to
# the sources: a reworded line would otherwise read as nothing to compare.
FRAMEWORK_LINE = re.compile(r"^framework: (.+)$")
ENGINE_LINE = re.compile(r"^JUnit Platform engine (\S+) \(([^)]+)\): known")
UNKNOWN_ENGINE_LINE = re.compile(r"^JUnit Platform engine (\S+): unknown")
PARALLEL_OFF = "no in-JVM parallelism enabled"
PARALLEL_VIA = re.compile(r"^in-JVM parallel(?:ism| execution) is enabled via (.+?)"
                          r"(?:, and the plugin refuses|; recordSequentially records)")
NATIVE_LINE = re.compile(r"^(?:native|Whether native) library (.+?) in (.+?)(?::| is reviewed)")
UNREAD = {"parallelism": "In-JVM parallelism could not be checked",
          "natives": "The test runtime classpath could not be checked"}
UNREAD_ENTRIES = re.compile(r"^\d+ classpath entries could not be checked")

ENGINE_SEGMENT = re.compile(r"\[engine:([^\]]+)\]")
# What marks a recorded cause as native code's: TouchRecorder's wordings, then GuardHooks', whose
# guards watch reviewed libraries' own native methods.
NATIVE_CAUSES = ("native", "SQLite extension loading", "Netty io_uring", "without its guard")
# The ids Doctor.KNOWN_ENGINES names: an engine it calls unknown is none of these.
KNOWN_ENGINES = ("junit-jupiter", "junit-vintage", "junit-platform-suite", "spock", "kotest",
                 "archunit", "jqwik")
LOADED = re.compile(r"was loaded[^:]*: (.+?)(?: from (\S+)|, since .*)?$")


def native_cause(reason):
    return any(mark in reason for mark in NATIVE_CAUSES)


def recorded_engines(map_dir):
    """`{engine id: tests}` over the map's `positions.tsv`, or None without the file. A test a
    suite ran counts for the suite's engine and for the one below it."""
    engines = Counter()
    try:
        with open(os.path.join(map_dir, sweep_data.POSITIONS_FILE), encoding="utf-8",
                  errors="replace") as handle:
            for line in handle:
                fields = line.rstrip("\n").split("\t", 2)
                if len(fields) == 3:
                    engines.update(set(ENGINE_SEGMENT.findall(fields[2])))
    except OSError:
        return None
    return dict(sorted(engines.items()))


def native_loads(archive):
    """The libraries whose load touched every class, `[{file, from, count}]`, from the recording's
    archived raw records; None when they cannot be read. A run of digits reads `#`, so a library
    extracted under a new name in each JVM is one."""
    loads = Counter()
    try:
        with tarfile.open(archive, "r:*") as tar:
            for member in tar:
                if not member.isfile() or os.path.basename(member.name) != sweep_data.TOUCHES_FILE:
                    continue
                for line in tar.extractfile(member).read().decode("utf-8", "replace").splitlines():
                    fields = line.split("\t")
                    if len(fields) < 3 or fields[1] != "all" or not native_cause(fields[2]):
                        continue
                    loaded = LOADED.search(fields[2])
                    if loaded:
                        loads[re.sub(r"\d+", "#", loaded.group(1)), loaded.group(2)] += 1
    except (OSError, tarfile.TarError, EOFError):
        return None
    return [{"file": name, "from": caller, "count": count}
            for (name, caller), count in sorted(loads.items(), key=lambda item: (item[0][0], item[0][1] or ""))]


def _findings(doctor):
    return [finding for finding in (doctor or {}).get("findings") or [] if isinstance(finding, dict)]


def read_doctor(doctor):
    """What the comparison needs of a `doctor.json`: the framework line's value, the engines it
    names, the parallelism it reads (`off`, or its source), the native libraries it lists, and
    which of these it said it could not read."""
    read = {"framework": None, "engines": [], "unknown_engines": [], "parallelism": None,
            "natives": [], "unread": [], "unread_entries": False}
    for finding in _findings(doctor):
        sentence = finding.get("sentence") or ""
        framework, engine = FRAMEWORK_LINE.match(sentence), ENGINE_LINE.match(sentence)
        unknown, via = UNKNOWN_ENGINE_LINE.match(sentence), PARALLEL_VIA.match(sentence)
        native = NATIVE_LINE.match(sentence)
        if framework:
            read["framework"] = framework.group(1)
        elif engine:
            read["engines"].append(engine.group(2).lower())
        elif unknown:
            read["unknown_engines"].append(unknown.group(1))
        elif sentence == PARALLEL_OFF:
            read["parallelism"] = "off"
        elif via:
            read["parallelism"] = via.group(1)
        elif native:
            read["natives"].append({"file": native.group(1), "in": native.group(2),
                                    "standing": finding.get("token")})
        elif UNREAD_ENTRIES.match(sentence):
            read["unread_entries"] = True
        else:
            read["unread"] += [what for what, opener in UNREAD.items() if sentence.startswith(opener)]
    return read


def _verdict(verdict, why):
    return {"verdict": verdict, "why": why}


def _named(engines):
    return ", ".join(f"{engine} ({count})" for engine, count in engines.items())


def compare_framework(said, engines):
    framework = said["framework"]
    if framework is None:
        return _verdict(NOT_COMPARED, "the doctor printed no framework line")
    if not engines:
        return _verdict(NOT_COMPARED, "the map places no test")
    off = OFF_PLATFORM.get(framework)
    if framework != PLATFORM and off is None:
        return _verdict(NOT_COMPARED, f"no recorded engine id is known for {framework}")
    if framework == PLATFORM:
        # `testng` is also the id of TestNG's own engine on the Platform, which the engines check
        # asks about; `junit4` is the agent's alone.
        wrong = [engine for engine in engines if engine == OFF_PLATFORM["JUnit 4, off the Platform"]]
    else:
        wrong = [engine for engine in engines if engine != off]
    if wrong:
        return _verdict(DISAGREE, f"the doctor reads {framework}; the recording ran {_named(engines)}")
    return _verdict(AGREE, f"{framework}; the recording ran {_named(engines)}")


def compare_engines(said, engines):
    """Every engine that ran is one the doctor names. One it names that ran nothing is on the
    classpath all the same, which is all the line says."""
    if not engines:
        return _verdict(NOT_COMPARED, "the map places no test")
    if said["framework"] != PLATFORM:
        return _verdict(NOT_COMPARED, "the doctor reads no JUnit Platform task")
    if "natives" in said["unread"]:
        return _verdict(NOT_COMPARED, "the doctor could not read the classpath")
    unnamed = [engine for engine in engines if engine not in said["engines"]]
    listed = ", ".join(said["engines"] + said["unknown_engines"]) or "none"
    if not unnamed:
        return _verdict(AGREE, f"the doctor names {listed}")
    if len(unnamed) <= len(said["unknown_engines"]) and not set(unnamed) & set(KNOWN_ENGINES):
        # An unknown engine is named by its class alone, so its id cannot be told from the line.
        return _verdict(AGREE, f"{', '.join(unnamed)} ran, taken for one the doctor calls unknown "
                               f"({', '.join(said['unknown_engines'])})")
    if said["unread_entries"]:
        return _verdict(NOT_COMPARED, f"{', '.join(unnamed)} ran and is not named, and the doctor "
                                      f"left classpath entries unread")
    return _verdict(DISAGREE, f"{', '.join(unnamed)} ran; the doctor names {listed}")


def compare_parallelism(said, facts):
    if "parallelism" in said["unread"]:
        return _verdict(NOT_COMPARED, "the doctor could not read it")
    if said["parallelism"] is None:
        return _verdict(NOT_COMPARED, "the doctor printed no parallelism line")
    if not facts or not facts.get("framework"):
        return _verdict(NOT_COMPARED, "the recording kept no task facts")
    recorded = facts.get("parallelism") or "off"
    if recorded == said["parallelism"]:
        return _verdict(AGREE, recorded)
    return _verdict(DISAGREE, f"the doctor reads {said['parallelism']}; the recording ran with {recorded}")


def _stem(name):
    """A library's name without what an extraction changes: its extension, digits and punctuation."""
    return re.sub(r"[^a-z]", "", re.sub(r"\.(so|dylib|jnilib|dll)\b.*$", "", name.lower()))


def _alike(one, other):
    """Whether one name holds the other; one as short as `lib` is held by any, so it says nothing."""
    short, long = sorted((_stem(one), _stem(other)), key=len)
    return len(short) > 3 and short in long


def unmatched_loads(loads, natives):
    """The loaded files no listed library is named like."""
    return [load for load in loads or []
            if not any(_alike(load["file"], native["file"]) for native in natives)]


def compare_natives(said, reasons):
    if "natives" in said["unread"]:
        return _verdict(NOT_COMPARED, "the doctor could not read the classpath")
    if reasons is None:
        return _verdict(NOT_COMPARED, "the recording kept no raw records")
    causes = {reason: count for reason, count in reasons.items() if native_cause(reason)}
    files = sorted({native["file"] for native in said["natives"]})
    listed = f"{len(files)} listed" + (f" ({', '.join(files[:5])}{', ...' if len(files) > 5 else ''})" if files else "")
    if not causes:
        return _verdict(AGREE, f"no native cause recorded; {listed}")
    happened = "; ".join(f"{reason} ({count})" for reason, count in causes.items())
    if files:
        return _verdict(AGREE, f"{happened}; {listed}")
    if said["unread_entries"]:
        return _verdict(NOT_COMPARED, f"{happened}; none listed, and the doctor left classpath entries unread")
    return _verdict(DISAGREE, f"{happened}; the doctor lists no native library")


def compare(check):
    """A project's check file as its entry of the merged one."""
    entry = {key: check.get(key) for key in ("status", "cause", "seconds", "task")}
    if check["status"] != "ran":
        return {**entry, "checks": {}, "disagreements": [], "notes": []}
    said, recorded = read_doctor(check["doctor"]), check["recorded"]
    checks = {"framework": compare_framework(said, recorded["engines"]),
              "engines": compare_engines(said, recorded["engines"]),
              "parallelism": compare_parallelism(said, recorded["task_facts"]),
              "natives": compare_natives(said, recorded["touch_all_reasons"])}
    notes = [f"{load['file']} was loaded{' from ' + load['from'] if load.get('from') else ''}, "
             f"and no listed library is named like it"
             for load in unmatched_loads(recorded["native_loads"], said["natives"])]
    return {**entry, "checks": checks, "notes": notes, "said": said, "recorded": recorded,
            "disagreements": [name for name in CHECKS if checks[name]["verdict"] == DISAGREE]}


def _failure(log_path):
    """A failed build's own cause: Gradle's line after `What went wrong`, else its last line."""
    try:
        with open(log_path, encoding="utf-8", errors="replace") as handle:
            lines = [line.strip() for line in handle if line.strip()]
    except OSError:
        return "no log"
    for at, line in enumerate(lines[:-1]):
        if line == "* What went wrong:":
            return lines[at + 1][:300]
    errors = [line for line in lines if line.startswith("[ERROR]")]
    return (errors[0] if errors else lines[-1] if lines else "an empty log")[:300]


def _ask(project, checkout, log_path):
    """Runs the measured task's doctor and returns `(exit code, seconds)`."""
    import run  # noqa: PLC0415  (the guest's flags, daemon and environment are the sweep's own)
    from commit_replay import plugin_task  # noqa: PLC0415

    if not run.maven_build.is_maven(project):
        # Not `run.gradle`, which reruns a build whose download failed after a pause of minutes.
        result, _ = run._build_once(
            checkout, project, [*run.INIT_SCRIPT_ARGS, plugin_task("yoriwakeDoctor", run.test_task_path(project)),
                                *run.TIMING_ARM_FLAGS], log_path, timeout=TIMEOUT_SECONDS)
        if result[0] == STALLED:
            run.stop_daemons(checkout)
        return result
    module = project.get("module") or ""
    classes = project.get("test_classes_task") or f"{run.test_task_name(project)}Classes"
    command, env = run.maven_arm(checkout, project,
                                 [*run.INIT_SCRIPT_ARGS, f":{module}:{classes}" if module else classes])
    maven = run.maven_build
    command.append(f"{maven.PLUGIN_GROUP}:{maven.PLUGIN_ARTIFACT}:{run.MAVEN_PLUGIN_VERSION}:doctor")
    return run.run(command, checkout, log_path, timeout=TIMEOUT_SECONDS, env=env)


def check_project(project, checkout, results_path, out, ask=_ask):
    """Runs the project's doctor beside its map and writes the check file and its evidence to `out`."""
    import run  # noqa: PLC0415

    os.makedirs(out, exist_ok=True)
    check = {"schema": SCHEMA, "project": project["name"], "task": run.test_task_path(project),
             "status": "no-map", "cause": "no map in the checkout", "seconds": None}
    map_dir = run.Seams(project, checkout).find_map()
    if map_dir:
        answer = os.path.join(map_dir, DOCTOR_FILE)
        # Removed first, so an earlier answer is never read as this one's.
        if os.path.exists(answer):
            os.remove(answer)
        log_path = os.path.join(out, LOG_FILE)
        code, check["seconds"] = ask(project, checkout, log_path)
        try:
            with open(answer, encoding="utf-8") as handle:
                doctor = json.load(handle)
        except (OSError, ValueError):
            doctor = None
        if code == STALLED:
            check.update(status="out-of-time", cause=f"stopped after {check['seconds']} s")
        elif code != 0:
            check.update(status="failed", cause=f"exit {code}: {_failure(log_path)}")
        elif doctor is None:
            check.update(status="failed", cause=f"the build wrote no readable {DOCTOR_FILE} beside the map")
        else:
            shutil.copy(answer, os.path.join(out, DOCTOR_FILE))
            check.update(status="ran", cause=None, doctor=doctor, recorded=recorded(map_dir, results_path))
        # The budget recording runs over this map, and its size is a figure of the sweep.
        if os.path.exists(answer):
            os.remove(answer)
    with open(os.path.join(out, CHECK_FILE), "w", encoding="utf-8") as handle:
        json.dump(check, handle, indent=1, sort_keys=True)
        handle.write("\n")
    return check


def recorded(map_dir, results_path):
    """What the recording saw, from its map and its results file."""
    try:
        with open(results_path, encoding="utf-8") as handle:
            results = json.load(handle)
    except (OSError, ValueError):
        results = {}
    archive = (results.get("capture_raw_archive") or {}).get("archive")
    return {"engines": recorded_engines(map_dir), "task_facts": sweep_data.task_facts(map_dir),
            "touch_all_reasons": results.get("capture_touch_all_reasons"),
            "native_loads": native_loads(os.path.join(os.path.dirname(HERE), archive)) if archive else None}


def merge(directory, planned):
    """Every planned project compared, or listed as missing without a file."""
    projects, missing = {}, []
    for name in sorted(set(planned)):
        try:
            with open(os.path.join(directory, name, "doctor", CHECK_FILE), encoding="utf-8") as handle:
                check = json.load(handle)
            if check.get("schema") != SCHEMA:
                raise ValueError(check.get("schema"))
            projects[name] = compare(check)
        except FileNotFoundError:
            missing.append(name)
        except (OSError, ValueError, TypeError, KeyError, AttributeError) as error:
            projects[name] = {"status": "unreadable", "cause": f"{CHECK_FILE}: {type(error).__name__}: {error}",
                              "seconds": None, "task": None, "checks": {}, "disagreements": [], "notes": []}
    seconds = [entry["seconds"] for entry in projects.values() if entry.get("seconds") is not None]
    ran = [entry for entry in projects.values() if entry["status"] == "ran"]
    return {"schema": SCHEMA, "projects": projects, "missing": missing,
            "checked": len(ran), "disagreeing": [name for name, entry in projects.items() if entry["disagreements"]],
            "verdicts": {check: dict(Counter(entry["checks"][check]["verdict"] for entry in ran))
                         for check in CHECKS},
            "seconds": round(sum(seconds), 1), "budget_runner_hours": BUDGET_RUNNER_HOURS}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("project", nargs="?", help="the project file to check")
    parser.add_argument("--results", help="the recording's results file (default: run.py's)")
    parser.add_argument("--merge", metavar="DIR", help="compare the projects' files under DIR")
    parser.add_argument("--planned", nargs="*", default=[], help="with --merge: the projects")
    parser.add_argument("--out", required=True, help="a directory; with --merge, the merged file")
    args = parser.parse_args(argv)
    if args.merge:
        merged = merge(args.merge, args.planned)
        with open(args.out, "w", encoding="utf-8") as handle:
            json.dump(merged, handle, indent=1, sort_keys=True)
            handle.write("\n")
        print(f"{merged['checked']} projects compared, disagreeing: "
              f"{', '.join(merged['disagreeing']) or 'none'}; missing: "
              f"{', '.join(merged['missing']) or 'none'}; {merged['seconds']} s of doctor")
        return 0
    if not args.project:
        parser.error("name a project file, or --merge DIR")
    with open(args.project, "rb") as handle:
        project = tomllib.load(handle)
    project.setdefault("name", os.path.splitext(os.path.basename(args.project))[0])
    import run  # noqa: PLC0415
    results = args.results or run.results_location(run.RESULTS, os.path.join(HERE, "logs"),
                                                   project["name"], run.DEFAULT_SHAPES)[0]
    # Absolute: a build is launched from inside the checkout, and its log is this script's.
    check = check_project(project, os.path.abspath(run.checkout_dir(project)), results,
                          os.path.abspath(args.out))
    entry = compare(check)
    print(f"{project['name']}: doctor {check['status']}"
          f"{' (' + check['cause'] + ')' if check['cause'] else ''} in {check['seconds']} s")
    for name, found in entry["checks"].items():
        print(f"  {name}: {found['verdict']}: {found['why']}")
    for note in entry["notes"]:
        print(f"  note: {note}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
