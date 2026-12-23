"""Tests for `doctor_check.py`: what the doctor said against what the recording saw.

The build is stubbed; the doctor's sentences are held to the Kotlin sources that write them. Cases
return a count of failed checks; one `test_*` entry point asserts.

    python3 bench/test_doctor_check.py
"""

import contextlib
import io
import json
import os
import re
import sys
import tarfile
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import doctor_check  # noqa: E402
import run  # noqa: E402
import sweep_data  # noqa: E402

SOURCES = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REPORT = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/report"
UNREVIEWED = "a native library that is not on the reviewed list was loaded"
SQLITE = "SQLite extension loading was enabled on a connection"
UNGUARDED = "org.sqlite.core.NativeDB was defined without its guard"
FOREIGN = "native code was reached through the foreign-function API"
JUPITER = "org.junit.jupiter.engine.JupiterTestEngine"
VINTAGE = "org.junit.vintage.engine.VintageTestEngine"
OFF = "no in-JVM parallelism enabled"
FACTS = {"framework": "junit-platform", "parallelism": None, "workers": 1}


def fail(message):
    print(f"  FAIL: {message}")
    return 1


def _doctor(*sentences):
    return {"findings": [{"token": "t", "sentence": sentence} for sentence in sentences]}


def _engine(cls, name):
    return f"JUnit Platform engine {cls} ({name}): known"


def _native(name, jar, tail="not reviewed (no entry); a test JVM that loads it may run every later test"):
    return f"native library {name} in {jar}: {tail}"


PLAIN = ("framework: junit-platform", OFF, _engine(JUPITER, "junit-jupiter"))


def _check(sentences=PLAIN, engines=None, facts=FACTS, reasons=None, loads=(), **over):
    """A project's check file for a doctor that printed `sentences`."""
    return {"schema": doctor_check.SCHEMA, "project": "p", "task": ":p:test", "status": "ran",
            "cause": None, "seconds": 30.0, "doctor": _doctor(*sentences),
            "recorded": {"engines": {"junit-jupiter": 3} if engines is None else engines,
                         "task_facts": facts, "touch_all_reasons": {} if reasons is None else reasons,
                         "native_loads": list(loads)}, **over}


def _verdicts(check):
    return {name: found["verdict"] for name, found in doctor_check.compare(check)["checks"].items()}


def _expect(what, check, **wanted):
    found = _verdicts(check)
    return sum(fail(f"{what}: {name} is {found[name]}, not {verdict}")
               for name, verdict in wanted.items() if found[name] != verdict)


def case_a_doctor_that_read_what_ran_agrees_on_every_check():
    found = _verdicts(_check())
    return 0 if set(found.values()) == {"agree"} else fail(f"{found}")


def case_the_framework_line_is_held_to_the_engine_ids_that_ran():
    junit4 = ("framework: JUnit 4, off the Platform", OFF)
    testng = ("framework: TestNG", OFF)
    return (_expect("JUnit 4 read, JUnit 4 ran", _check(junit4, {"junit4": 2}),
                    framework="agree", engines="not-compared")
            + _expect("JUnit 4 read, the Platform ran", _check(junit4), framework="disagree")
            + _expect("the Platform read, JUnit 4 ran", _check(engines={"junit4": 2}), framework="disagree")
            + _expect("TestNG read, TestNG ran", _check(testng, {"testng": 2}), framework="agree")
            + _expect("TestNG read, Jupiter ran", _check(testng), framework="disagree")
            + _expect("a map that places no test", _check(engines={}),
                      framework="not-compared", engines="not-compared")
            + _expect("no framework line", _check((OFF,)), framework="not-compared")
            + _expect("a framework no id is known for", _check(("framework: JUnit 3 or plain test classes", OFF)),
                      framework="not-compared"))


def case_an_engine_that_ran_and_is_not_named_disagrees():
    both = {"junit-jupiter": 3, "junit-vintage": 1}
    kotest = _engine("io.kotest.X", "Kotest") + ", and every Kotest spec runs under selection"
    unknown = "JUnit Platform engine io.cucumber.X: unknown, so a test JVM that runs it applies"
    unread = "2 classpath entries could not be checked: not read (a.jar, b.jar)"
    return (_expect("vintage unnamed", _check(engines=both), engines="disagree")
            + _expect("vintage named", _check((*PLAIN, _engine(VINTAGE, "junit-vintage")), both), engines="agree")
            + _expect("named and not run", _check((*PLAIN, _engine(VINTAGE, "junit-vintage"))), engines="agree")
            + _expect("Kotest", _check((*PLAIN, kotest), {"kotest": 4}), engines="agree")
            + _expect("one the doctor calls unknown", _check((*PLAIN, unknown), {"cucumber": 4}), engines="agree")
            + _expect("vintage unnamed beside an unknown one", _check((*PLAIN, unknown), both), engines="disagree")
            + _expect("two ran for one unknown", _check((*PLAIN, unknown), {"cucumber": 4, "other": 1}),
                      engines="disagree")
            + _expect("entries left unread", _check((*PLAIN, unread), both), engines="not-compared")
            + _expect("a classpath left unread",
                      _check((*PLAIN, "The test runtime classpath could not be checked: x"), both),
                      engines="not-compared", natives="not-compared"))


def case_parallelism_is_held_to_the_recorded_task_facts():
    source = "junit.jupiter.execution.parallel.enabled in the test task's system properties"
    via = ("framework: junit-platform", f"in-JVM parallelism is enabled via {source}; recordSequentially "
                                        f"records the map one test at a time")
    refused = ("framework: junit-platform", f"in-JVM parallel execution is enabled via {source}, and the "
                                            f"plugin refuses to capture under it")
    recorded = {**FACTS, "parallelism": source}
    return (_expect("off, ran in parallel", _check(facts=recorded), parallelism="disagree")
            + _expect("on, ran off", _check(via), parallelism="disagree")
            + _expect("on and on", _check(via, facts=recorded), parallelism="agree")
            + _expect("refused and on", _check(refused, facts=recorded), parallelism="agree")
            + _expect("no facts", _check(facts=None), parallelism="not-compared")
            + _expect("facts with no framework", _check(facts={**FACTS, "framework": None}),
                      parallelism="not-compared")
            + _expect("not read", _check(("In-JVM parallelism could not be checked: x",)),
                      parallelism="not-compared"))


def case_a_native_cause_with_no_library_listed_disagrees():
    listed = (*PLAIN, _native("libfoo.so", "foo-1.jar"))
    other = {"a child process was started": 3}
    return (_expect("loaded, none listed", _check(reasons={UNREVIEWED: 1}), natives="disagree")
            + _expect("foreign function, none listed", _check(reasons={FOREIGN: 1}), natives="disagree")
            + _expect("a guarded call, none listed", _check(reasons={SQLITE: 1}), natives="disagree")
            + _expect("a lost guard, none listed", _check(reasons={UNGUARDED: 1}), natives="disagree")
            + _expect("loaded, none listed, entries unread",
                      _check((*PLAIN, "2 classpath entries could not be checked: x"), reasons={UNREVIEWED: 1}),
                      natives="not-compared")
            + _expect("loaded and listed", _check(listed, reasons={UNREVIEWED: 1}), natives="agree")
            + _expect("listed, never loaded", _check(listed), natives="agree")
            + _expect("another cause", _check(reasons=other), natives="agree")
            + _expect("no raw records", {**_check(), "recorded": {**_check()["recorded"],
                                                                  "touch_all_reasons": None}},
                      natives="not-compared"))


def case_a_loaded_file_named_like_no_listed_library_is_a_note():
    listed = (*PLAIN, _native("libsnappyjava.so", "snappy.jar"),
              _native("liblz4-java.so", "lz4.jar"), _native("librocksdbjni-linux64.so", "rocksdb.jar"),
              "Whether native library libz.so in z.jar is reviewed could not be checked: why")
    loads = [{"file": "snappy-#.#-libsnappyjava.so", "from": "org.xerial.X", "count": 1},
             {"file": "liblz#-java-#.so", "from": "net.jpountz.X", "count": 1},
             {"file": "librocksdbjni#.so", "from": "org.rocksdb.X", "count": 1},
             {"file": "jna#.tmp", "from": "com.sun.jna.Native", "count": 2},
             {"file": "lib#.so", "from": None, "count": 1}]
    entry = doctor_check.compare(_check(listed, reasons={UNREVIEWED: 3}, loads=loads))
    failures = 0
    if len(entry["notes"]) != 2 or "jna#.tmp was loaded from com.sun.jna.Native" not in entry["notes"][0]:
        failures += fail(f"the notes read {entry['notes']}")
    if entry["disagreements"]:
        failures += fail("a load under another name counted as a disagreement")
    if [native["file"] for native in entry["said"]["natives"]] != ["libsnappyjava.so", "liblz4-java.so",
                                                                    "librocksdbjni-linux64.so", "libz.so"]:
        failures += fail(f"the listed libraries read {entry['said']['natives']}")
    return failures


def case_the_engines_and_the_loads_are_read_from_the_map_and_the_raw_records():
    with tempfile.TemporaryDirectory() as root:
        with open(os.path.join(root, sweep_data.POSITIONS_FILE), "w", encoding="utf-8") as handle:
            handle.write("j\t1\t[engine:junit-platform-suite]/[suite:S]/[engine:junit-jupiter]/[class:A]\n"
                         "j\t3\t[engine:junit-jupiter]/[class:B]/[method:m()]\n")
        engines = doctor_check.recorded_engines(root)
        raw = os.path.join(root, "worker-1")
        os.makedirs(raw)
        with open(os.path.join(raw, sweep_data.TOUCHES_FILE), "w", encoding="utf-8") as handle:
            handle.write(f"1\tall\t{UNREVIEWED}: jna12.tmp from com.sun.jna.Native\n"
                         f"3\tall\t{UNREVIEWED}: jna7.tmp from com.sun.jna.Native\n"
                         "5\tall\ta reviewed native library was loaded without its condition: libz.so, since x\n"
                         f"7\tall\t{FOREIGN}: from a.B\n"
                         "9\tall\ta child process was started\n9\tlookup\t*\n"
                         f"9\tlookup\t{UNREVIEWED}: libno.so\n")
        archive = os.path.join(root, "raw.tar.gz")
        with tarfile.open(archive, "w:gz") as tar:
            tar.add(raw, "raw/worker-1")
        loads = doctor_check.native_loads(archive)
        absent = doctor_check.recorded_engines(raw), doctor_check.native_loads(archive + ".none")
    failures = 0
    if engines != {"junit-jupiter": 2, "junit-platform-suite": 1}:
        failures += fail(f"the engines read {engines}")
    if loads != [{"file": "jna#.tmp", "from": "com.sun.jna.Native", "count": 2},
                 {"file": "libz.so", "from": None, "count": 1}]:
        failures += fail(f"the loads read {loads}")
    if absent != (None, None):
        failures += fail(f"an absent file read {absent}")
    return failures


def case_the_sentences_read_are_the_ones_the_doctor_writes():
    """A reworded line would read as nothing to compare, on every project at once."""
    failures = 0
    texts = {}
    for name in ("Doctor.kt", "AuditCompute.kt"):
        with open(os.path.join(SOURCES, REPORT, name), encoding="utf-8") as handle:
            texts[name] = re.sub(r'"\s*\+\s*"', "", handle.read())
    for name, wanted in (
            ("Doctor.kt", '"framework: $it"'), ("Doctor.kt", f'"{OFF}"'),
            ("Doctor.kt", '"in-JVM parallelism is enabled via ${facts.parallelism}; recordSequentially records '),
            ("AuditCompute.kt", '"in-JVM parallel execution is enabled via $source, and the plugin refuses '),
            ("Doctor.kt", '"JUnit Platform engine $engine (Kotest): known'),
            ("Doctor.kt", '"JUnit Platform engine $engine ($id): known"'),
            ("Doctor.kt", '"JUnit Platform engine $engine: unknown'),
            ("Doctor.kt", '"${native.fileName} in ${native.holder}"'),
            ("Doctor.kt", '"native library $name: reviewed'), ("Doctor.kt", '"native library $name: not reviewed'),
            ("Doctor.kt", 'notChecked("Whether native library $name is reviewed"'),
            ("Doctor.kt", 'notChecked("In-JVM parallelism"'),
            ("Doctor.kt", 'notChecked("The test runtime classpath"'),
            ("Doctor.kt", 'notChecked("${scan.unread.size} classpath entries"'),
            ("Doctor.kt", '"$what could not be checked: $cause"')):
        if wanted not in texts[name]:
            failures += fail(f"{name} no longer writes {wanted}")
    known = re.findall(r'"\S+" to "([^"]+)"', texts["Doctor.kt"].split("val KNOWN_ENGINES = mapOf(")[1].split("\n    )")[0])
    if sorted(known) != sorted(doctor_check.KNOWN_ENGINES):
        failures += fail(f"the doctor names the engines {known}")
    capture = os.path.join(SOURCES, "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture")
    with open(os.path.join(capture, "TouchRecorder.java"), encoding="utf-8") as handle:
        recorder = handle.read()
    with open(os.path.join(capture, "..", "contract", "AgentContract.java"), encoding="utf-8") as handle:
        shared = dict(re.findall(r'String (\w+) = "([^"]+)";', handle.read()))
    causes = re.findall(r'TOUCH_ALL, "([^"]+)', recorder)
    causes += [shared[name] for name in re.findall(r"TOUCH_ALL, AgentContract\.(\w+)", recorder)]
    with open(os.path.join(capture, "GuardHooks.java"), encoding="utf-8") as handle:
        guards = handle.read()
    for cause in (f'"{SQLITE}"', '"Netty io_uring was given an operation outside its own', '" was defined without its guard'):
        if cause not in guards or not doctor_check.native_cause(cause):
            failures += fail(f"GuardHooks.java no longer records {cause}, or it is not taken for native code's")
    if not causes or UNREVIEWED + ": " not in causes or FOREIGN not in causes:
        failures += fail(f"the recorder's causes read {causes}")
    for cause in causes:
        if doctor_check.native_cause(cause) != ("librar" in cause or cause == FOREIGN):
            failures += fail(f"{cause!r} is taken for the wrong kind of cause")
    return failures


def _run_check(root, ask, with_map=True):
    """`check_project` over a checkout holding a map with an old answer, the build stubbed."""
    checkout, out = os.path.join(root, "checkout"), os.path.join(root, "out")
    map_dir = os.path.join(checkout, ".gradle", "yoriwake", "m-test-0")
    os.makedirs(map_dir)
    if with_map:
        open(os.path.join(map_dir, "coverage.tsv"), "w").close()
    with open(os.path.join(map_dir, "doctor.json"), "w", encoding="utf-8") as handle:
        json.dump(_doctor("framework: stale"), handle)
    results = os.path.join(root, "results.json")
    with open(results, "w", encoding="utf-8") as handle:
        json.dump({"capture_touch_all_reasons": {FOREIGN: 2}}, handle)
    doctor_check.check_project({"name": "p", "module": "m"}, checkout, results, out,
                               ask=lambda project, where, log: ask(map_dir, log))
    with open(os.path.join(out, "check.json"), encoding="utf-8") as handle:
        return json.load(handle)


def case_a_doctor_that_did_not_answer_is_named_never_read_from_an_earlier_answer():
    def answers(map_dir, log):
        with open(os.path.join(map_dir, "doctor.json"), "w", encoding="utf-8") as handle:
            json.dump(_doctor(*PLAIN), handle)
        return 0, 12.5

    def breaks(map_dir, log):
        with open(log, "w", encoding="utf-8") as handle:
            handle.write("* What went wrong:\nTask 'x' not found.\n\nBUILD FAILED\n")
        return 1, 2.0

    failures = 0
    for what, ask, with_map, wanted in (
            ("answered", answers, True, ("ran", None, 12.5)),
            ("silent", lambda *_: (0, 3.0), True,
             ("failed", "the build wrote no readable doctor.json beside the map", 3.0)),
            ("broken", breaks, True, ("failed", "exit 1: Task 'x' not found.", 2.0)),
            ("stopped", lambda *_: (run.STALLED, 300.0), True, ("out-of-time", "stopped after 300.0 s", 300.0)),
            ("without a map", answers, False, ("no-map", "no map in the checkout", None))):
        with tempfile.TemporaryDirectory() as root:
            check = _run_check(root, ask, with_map)
            kept = os.path.exists(os.path.join(root, "checkout", ".gradle", "yoriwake", "m-test-0", "doctor.json"))
        if kept and with_map:
            failures += fail(f"{what}: the doctor's answer stays in the map")
        if (check["status"], check["cause"], check["seconds"]) != wanted:
            failures += fail(f"{what}: {check['status']}, {check['cause']}, {check['seconds']}")
        entry = doctor_check.compare(check)
        if wanted[0] == "ran" and entry["checks"]["natives"]["verdict"] != "disagree":
            failures += fail("the recording's causes did not reach the comparison")
        if wanted[0] != "ran" and (entry["checks"] or entry["disagreements"]):
            failures += fail(f"{what}: compared all the same")
    return failures


def case_the_measured_task_s_own_doctor_is_asked_on_gradle_and_on_maven():
    seen = {}
    saved = run._build_once, run.stop_daemons, run.run, run.maven_build.executable, run.maven_build.staged_jacoco
    run._build_once = lambda checkout, project, args, log, timeout=None: (
        seen.update(gradle=args, limit=timeout) or ((run.STALLED, 300.0), {}))
    run.stop_daemons = lambda checkout: seen.update(stopped=checkout)
    run.run = lambda command, *args, **kwargs: seen.update(maven=command, maven_limit=kwargs["timeout"]) or (0, 1.0)
    run.maven_build.executable = lambda checkout, project=None: "mvn"
    run.maven_build.staged_jacoco = lambda checkout: False
    try:
        answered = doctor_check._ask({"name": "g", "module": "a:b", "test_task": "jvmTest"}, "/c", "/log")
        doctor_check._ask({"name": "m", "module": "app", "build": "maven"}, "/c", "/log")
    finally:
        run._build_once, run.stop_daemons, run.run, run.maven_build.executable, run.maven_build.staged_jacoco = saved
    failures = 0
    if ":a:b:yoriwakeDoctorJvmTest" not in seen["gradle"] or run.INIT_SCRIPT not in seen["gradle"]:
        failures += fail(f"the Gradle build is {seen['gradle']}")
    if answered != (run.STALLED, 300.0) or seen.get("stopped") != "/c":
        failures += fail(f"a stopped build answered {answered}, its daemons stopped: {seen.get('stopped')}")
    if "yoriwakeDoctor" in seen["gradle"]:
        failures += fail("the project's doctor is asked, which builds every test task")
    maven = seen["maven"]
    if "test-compile" not in maven or not maven[-1].endswith(":doctor") or "-DskipTests" not in maven \
            or f"-D{run.maven_build.ENABLED_PROPERTY}=false" in maven:
        failures += fail(f"the Maven build is {maven}")
    if (seen["limit"], seen["maven_limit"]) != (doctor_check.TIMEOUT_SECONDS,) * 2:
        failures += fail("a doctor build has no limit of its own")
    return failures


def _merged(root, checks, planned):
    for name, check in checks.items():
        folder = os.path.join(root, name, "doctor")
        os.makedirs(folder)
        with open(os.path.join(folder, "check.json"), "w", encoding="utf-8") as handle:
            json.dump(check, handle)
    return doctor_check.merge(root, planned)


def case_the_merge_lists_every_planned_project_and_sums_the_doctor_s_seconds():
    failed = {"schema": doctor_check.SCHEMA, "project": "c", "task": "t", "status": "failed",
              "cause": "exit 1: x", "seconds": 5.0}
    with tempfile.TemporaryDirectory() as root:
        merged = _merged(root, {"a": _check(), "b": _check(reasons={UNREVIEWED: 1}), "c": failed,
                                "d": _check(schema="other"), "e-extra": _check()},
                         ["b", "a", "c", "d", "e", "a"])
    failures = 0
    if sorted(merged["projects"]) != ["a", "b", "c", "d"] or merged["missing"] != ["e"] \
            or merged["projects"]["d"]["status"] != "unreadable":
        failures += fail(f"projects {sorted(merged['projects'])}, missing {merged['missing']}")
    if merged["disagreeing"] != ["b"] or merged["checked"] != 2 or merged["seconds"] != 65.0:
        failures += fail(f"{merged['disagreeing']} disagree of {merged['checked']}, {merged['seconds']} s")
    if merged["verdicts"]["natives"] != {"agree": 1, "disagree": 1}:
        failures += fail(f"the verdicts read {merged['verdicts']}")
    return failures


def case_a_disagreement_and_a_missing_project_exit_0():
    with tempfile.TemporaryDirectory() as root:
        _merged(root, {"b": _check(reasons={UNREVIEWED: 1})}, ["b"])
        out = os.path.join(root, "doctor-check.json")
        with contextlib.redirect_stdout(io.StringIO()) as printed:
            code = doctor_check.main(["--merge", root, "--planned", "b", "z", "--out", out])
        written = os.path.isfile(out)
    if code or not written or "disagreeing: b; missing: z" not in printed.getvalue():
        return fail(f"exit {code}, {printed.getvalue()!r}")
    return 0


def test_doctor_check():
    failures = 0
    for name, case in sorted(globals().items()):
        if name.startswith("case_"):
            print(name)
            failures += case()
    assert failures == 0, f"{failures} check(s) failed"


if __name__ == "__main__":
    test_doctor_check()
    print("ok")
