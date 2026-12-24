"""
What optimistic mode would have cost over one sweep: the tests a selecting run would have left out
and the induced failures it would have missed had it dropped a set of shared-JVM rules. It reads a
sweep's merged shared-arm results (every file at one plugin commit, fixtures left out) and each
narrowed row's kept map and decision record, and has the agent decide the optimistic selection
without a build (`Replay.java` with `yoriwake.mode=optimistic`).

The agent's answer is the only one that knows when the mode runs every test: a changed class that
tests loaded and none executed has no rule on any test's line, and the mode drops the window that
would have stood for it. Such a row is a full run, counted in `full_runs`: it may run more tests
than the safe rule, and it misses nothing. A row is in no figure, and is counted in `undecided`
with its reason in `problems`, when its map or record is missing or unreadable, when a self-check
fails, when it selected by whole classes (no record says which sibling kept a class), or when the
agent in safe mode does not give the row's own narrowed selection back.

Pins, declared dependencies, classes that run whole and tests another depends on are judged when
the tests run, not by the selector the agent is asked. No mode drops them, so a test whose rule line
holds one of them stays. The last two are on a rule line only where no window had selected the test
already: a test left out here may still run with its class or for a test that depends on it. That
happens to JUnit 4 classes with a runner of their own and to TestNG, whose tests left out are counted
in `runner_unsaid`: so many at most run after all.

Beside it, the rule lines give an answer of their own:

- A test stays under a loosened set L when its rule line holds a rule outside L and outside the
  class rounding rules; a test holding `class-runs-whole` always stays (its class runs whole,
  whatever the selection), so does one holding `depended-on` (no record names the test that needs
  it), and one kept only by `class-granularity` stays when a test of its class stays.
- An induced failure is at risk under L when a decided test it joins to holds a rule in L, or is one
  the record ran and the agent leaves out, and missed when one of those tests would not stay. A
  failure that joins to no decided test is at risk and missed: evidence that cannot be read does not
  clear a miss.
- The gain is (`decision_included` - optimistic count) / `decision_rows`, from the same record.

For the pair below it is a cross-check of the agent: `differs` names each row where the two select
other tests, the full runs among them. For the other sets it is all there is, so their figures do
not know a full run.

Optimistic mode drops the pair `shares-jvm-changed-class` + `shares-jvm-changed-bytes`. For each
row it reports what the mode leaves out (the safe count minus the optimistic count) and the induced
failures the optimistic selection would not have run: the default's own misses plus the failures
only the pair caught, or none on a full run. A bar (enough at-risk failures over enough projects, at
most 1% missed pooled and per median project, at most three projects over 5%, a median gain over
single-JVM rows of at least 10 points) is printed as information, not as a verdict. The other sets
are reported as information only.

Self-check: with every shared-JVM window on the row's rule lines loosened and rounding off, every
row's optimistic selection must be its `coverage_only_included` / `coverage_only_digest` (which
the harness writes by dropping every `shares-jvm-` rule, so a window added later cannot break
it), and with nothing loosened its `included` set; a row that fails is left out and named in the
report's `problems`, and the run exits 1.

    python3 bench/optimistic_replay.py --results <merged shared files> --archive <evidence root> \
        [--agent <agent.jar, or a directory holding the published plugin>]

Needs a JVM on the PATH and the agent the sweep measured, by default the one built in this checkout.

Writes `optimistic-replay.json` (or `--out`), also when it exits 1 (rows undecided) or 2 (every row).
Results at two plugin commits end it with 1 and no file: one agent cannot answer for both.
"""

import argparse
import collections
import glob
import json
import os
import re
import shutil
import statistics
import subprocess
import sys
import tempfile
import tomllib
import urllib.parse
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import replay_decisions  # noqa: E402
import run  # noqa: E402

REPORT = "optimistic-replay.json"
CHANGED_CLASS = "shares-jvm-changed-class"
CHANGED_BYTES = "shares-jvm-changed-bytes"
UNOBSERVED = "shares-jvm-unobserved"
UNPOSITIONED = "shares-jvm-unpositioned"
PAIR = frozenset({CHANGED_CLASS, CHANGED_BYTES})
FOUR = frozenset({CHANGED_CLASS, CHANGED_BYTES, UNOBSERVED, UNPOSITIONED})
JUDGED = "pair"
MODE_INPUT = "yoriwake.mode"
FULL_RUN = "included/FULL_RUN"
GRANULARITY_INPUT = replay_decisions.INPUT_NOTE_PREFIX + "yoriwake.select.classGranularity"
# The agent as the published plugins carry it.
PACKED_AGENT = "yoriwake-agent.jar"
# The engines whose tests may run because of a test beside them, which a rule line may not say.
RUNNER_ENGINES = ("[engine:junit-vintage]", "[engine:testng]")
# Exit codes: a row undecided, and no row decided.
SOME_UNDECIDED, NONE_DECIDED = 1, 2
SETS = {"pair": PAIR, "four": FOUR, CHANGED_CLASS: frozenset({CHANGED_CLASS}),
        CHANGED_BYTES: frozenset({CHANGED_BYTES}), UNOBSERVED: frozenset({UNOBSERVED}),
        UNPOSITIONED: frozenset({UNPOSITIONED})}

CLASS_GRANULARITY = "class-granularity"
CLASS_RUNS_WHOLE = "class-runs-whole"
ALWAYS_STAY = frozenset({CLASS_RUNS_WHOLE, run.DEPENDED_ON_RULE})
ROUNDING = ALWAYS_STAY | {CLASS_GRANULARITY}
NO_RULE = frozenset({"none", "unknown"})
# What the test JVM's filter keeps on its own, after the selector and whatever the mode.
FILTER_KEEPS = ALWAYS_STAY | {"always-run", "declares-changed-path"}

# The bar, fixed before any sweep was evaluated against it.
MAX_POOLED = 0.01
MIN_AT_RISK = 200
MIN_PROJECTS, MIN_PROJECT_AT_RISK = 10, 10
MAX_MEDIAN = 0.01
OVER_LIMIT, MAX_OVER = 0.05, 3
MIN_GAIN = 0.10

_SEGMENT = re.compile(r"\[([a-z-]+):([^\]]*)\]")
_CLASS_KINDS = ("class", "runner", "spec", "class-template")
_METHOD_KINDS = ("method", "test", "feature", "test-template", "iteration")


def test_identity(test_id):
    """`(class, method)` of a decided unique id as JUnit XML names them, for joining a failure (the
    class a test runs under is `run.record_class`): nested classes joined
    with `$`, escapes decoded, the method as its last segment spells it. Either half may be None."""
    classes, method = [], None
    for kind, value in _SEGMENT.findall(test_id):
        value = urllib.parse.unquote(value)
        if kind in _CLASS_KINDS:
            classes = [value]
        elif kind == "fq-nested-class":
            # Declared in a supertype, whose name the XML gives it.
            classes = [value]
        elif kind == "nested-class" and classes:
            classes.append(value)
        elif kind in _METHOD_KINDS:
            method = value
    return ("$".join(classes) if classes else None), method


def rounding_class(test_id):
    """The outermost class a decided id names, which class rounding keeps whole, or None."""
    return next((value for kind, value in _SEGMENT.findall(test_id) if kind in _CLASS_KINDS), None)


def kept(rules, loosened, rounding=True):
    """The tests that stay when `loosened` is dropped from every rule line."""
    stays = {test for test, tokens in rules.items()
             if any(t not in loosened and t not in ROUNDING and t not in NO_RULE for t in tokens)}
    if not rounding:
        return stays
    classes = {rounding_class(test) for test in stays}
    # A class the plugin cannot filter runs whole on every selecting run, so no loosened set
    # reaches its tests; nor may one drop a test whose dependent is not named; a class-granularity
    # test only follows a sibling that stays.
    return stays | {test for test, tokens in rules.items()
                    if not ALWAYS_STAY.isdisjoint(tokens)
                    or (CLASS_GRANULARITY in tokens and rounding_class(test) in classes)}


class Joiner:
    """Joins an induced failure (`class::name` from JUnit XML) to the decided tests it ran as."""

    def __init__(self, rules, names_runners=True):
        """`names_runners`: whether a failure's key names the class an inherited nested test ran
        under (`sweep_data.names_runners`). Where it does not, a nested class's failure also joins
        the tests of that name in every nested class of its simple name: an id from before JUnit
        5.14.5 and 6.2 does not say which class declares it."""
        self.names_runners = names_runners
        self.nested = collections.defaultdict(list)
        self.by_name = collections.defaultdict(list)
        self.by_class = collections.defaultdict(list)
        for test in rules:
            klass, method = test_identity(test)
            if klass is None:
                continue
            if run.RECORD_NESTED_SEGMENT.search(test) and method is not None:
                self.nested[(klass.rpartition("$")[2], method.split("(", 1)[0])].append(test)
            # Also under the class it runs as, which a per-method key names (`runner_and_name`).
            for name in {klass, run.record_class(test) or klass}:
                self.by_class[name].append(test)
                if method is not None:
                    self.by_name[(name, method)].append(test)
                    bare = method.split("(", 1)[0]
                    if bare != method:
                        self.by_name[(name, bare)].append(test)

    def join(self, failure):
        """`(how, tests)`: `exact` on the full display name, `method` on the method a per-method
        or parameterised name starts with or a parameterised class's name ends with, `class` on
        every decided test of its class (display names that name no method: `@Nested` and Spock
        features); `(None, [])` when none."""
        klass, _, name = failure.partition("::")
        runner, name = run.sweep_data.runner_and_name(klass, name.strip('"'))
        if runner in self.by_class:
            klass = runner
        method = name.split(run.KEY_SEPARATOR, 1)[0].removesuffix("()")
        # A JUnit 4 parameterised class names its tests `[params] > method[params]`: the last
        # segment is the method the record decided.
        last = name.rsplit(run.KEY_SEPARATOR, 1)[-1]
        for how, key in (("exact", name), ("method", method.split("(", 1)[0]),
                         ("method", method.split("(", 1)[0].split("[", 1)[0]), ("method", last)):
            found = self.by_name.get((klass, key), [])
            if "$" in klass and not self.names_runners:
                same = self.nested.get((klass.rpartition("$")[2], key.split("(", 1)[0]), [])
                found = found + [test for test in same if test not in found]
            if found:
                return how, found
        outer = klass
        while outer not in self.by_class and "$" in outer:
            outer = outer.rsplit("$", 1)[0]
        if outer in self.by_class:
            return "class", [t for k, tests in self.by_class.items()
                             if k == outer or k.startswith(outer + "$") for t in tests]
        return None, []


def evaluate_row(row, rules, loosened, answer=None):
    """One row's at-risk and missed failures, its optimistic count and its gain under `loosened`:
    from the agent's `answer` where given, else from the rule lines."""
    stays = answer["included"] if answer else kept(rules, loosened)
    joiner = Joiner(rules, run.sweep_data.names_runners(row))
    at_risk = missed = 0
    joins = collections.Counter()
    missed_tests = []
    for failure in row.get("induced") or []:
        how, tests = joiner.join(failure)
        joins[how or "unjoined"] += 1
        if not tests:
            at_risk += 1
            missed += 1
            missed_tests.append(failure)
            continue
        # The mode also drops a window of the line-only setting, which carries a token of its own.
        if any(set(rules[t]) & loosened
               or answer and t not in stays and not NO_RULE.issuperset(rules[t]) for t in tests):
            at_risk += 1
            if any(t not in stays for t in tests):
                missed += 1
                missed_tests.append(failure)
    if answer and answer["full_run"]:
        missed, missed_tests = 0, []
    rows = row.get("decision_rows") or 0
    gain = (row["decision_included"] - len(stays)) / rows if rows else None
    return {"at_risk": at_risk, "missed": missed, "missed_tests": missed_tests,
            "optimistic_included": len(stays), "gain": gain, "joins": dict(joins)}


def self_check(row, decisions):
    """None when the evaluator reproduces the row's own fields, else what differs."""
    rules = decisions["rules"]
    if kept(rules, frozenset()) != set(decisions["included"]):
        return "nothing loosened does not give the included set"
    windows = frozenset(t for tokens in rules.values() for t in tokens
                        if t.startswith(run.SHARES_JVM_RULE_PREFIX))
    beneath = sorted(kept(rules, windows, rounding=False))
    if len(beneath) != row.get("coverage_only_included") \
            or run.selected_digest(beneath) != row.get("coverage_only_digest"):
        return (f"every window loosened ({', '.join(sorted(windows)) or 'none'}) does not give "
                "coverage_only_included/_digest")
    return None


def judge(per_project, gains):
    """The bar over `{project: (at_risk, missed)}` and the single-JVM rows' gains."""
    at_risk = sum(r for r, _ in per_project.values())
    missed = sum(m for _, m in per_project.values())
    rates = {p: m / r for p, (r, m) in per_project.items() if r}
    large = sorted(p for p, (r, _) in per_project.items() if r >= MIN_PROJECT_AT_RISK)
    median = statistics.median(rates[p] for p in large) if large else None
    over = sorted(p for p, rate in rates.items() if rate > OVER_LIMIT)
    gain = statistics.median(gains) if gains else None
    checks = {
        "at_risk_at_least_200": at_risk >= MIN_AT_RISK,
        "projects_with_10_at_least_10": len(large) >= MIN_PROJECTS,
        "pooled_at_most_1pct": bool(at_risk) and missed / at_risk <= MAX_POOLED,
        "median_project_at_most_1pct": median is not None and median <= MAX_MEDIAN,
        "at_most_3_projects_over_5pct": len(over) <= MAX_OVER,
        "gain_at_least_10pp": gain is not None and gain >= MIN_GAIN,
    }
    measured = checks["at_risk_at_least_200"] and checks["projects_with_10_at_least_10"]
    return {"at_risk": at_risk, "missed": missed,
            "pooled": missed / at_risk if at_risk else None,
            "projects_at_least_10": large, "median_project_rate": median,
            "projects_over_5pct": over, "gain_rows": len(gains), "median_gain": gain,
            "checks": checks, "measured": measured, "qualifies": all(checks.values())}


def fixture(project):
    """Whether the public harness marks the project a fixture (a demo, or a copy of another)."""
    path = os.path.join(HERE, "projects", f"{project}.toml")
    if not os.path.isfile(path):
        return False
    with open(path, "rb") as handle:
        return bool(tomllib.load(handle).get("fixture"))


def corpus(results_dir):
    """`([(project, data)], plugin_commit)`: the sweep's shared-arm results files, fixtures
    dropped. Every file must be at one plugin commit, which the result names."""
    texts = {}
    for path in glob.glob(os.path.join(results_dir, "*.json")):
        if not path.endswith((".isolated.json", ".budget.json")):
            with open(path, encoding="utf-8") as handle:
                texts[os.path.basename(path)] = handle.read()
    out, commits = [], collections.defaultdict(list)
    for name, text in sorted(texts.items()):
        project = name[:-len(".json")]
        try:
            data = json.loads(text)
        except ValueError:
            continue
        if not isinstance(data, dict) or data.get("control") or "mutations" not in data:
            continue
        commits[str(data.get("plugin_commit"))].append(name)
        if fixture(project):
            continue
        out.append((project, data))
    if len(commits) > 1:
        raise SystemExit("results at more than one plugin commit: " + "; ".join(
            f"{commit}: {', '.join(names)}" for commit, names in sorted(commits.items())))
    return out, (next(iter(commits)) if commits else None)


def eligible(row):
    return row.get("decision_outcome") == "narrowed" and row.get("rules_basis") == "complete" \
        and not row.get("control")


COST_FIELDS = ("rows", "full_runs", "suite", "safe", "optimistic", "left_out", "induced",
               "default_missed", "optimistic_missed")


def cost(row, pair, full_run=False):
    """What optimistic mode leaves out of one row and the induced failures it would not have run:
    the default's misses and those only the pair caught (`pair`, the row's pair evaluation), or
    none when it ran everything. `left_out` is negative where the safe selection was smaller."""
    missed = set() if full_run else set(row.get("missed") or []) | set(pair["missed_tests"])
    return {"rows": 1, "full_runs": int(full_run), "suite": row.get("decision_rows") or 0,
            "safe": row["decision_included"], "optimistic": pair["optimistic_included"],
            "left_out": row["decision_included"] - pair["optimistic_included"],
            "induced": len(row.get("induced") or []),
            "default_missed": len(row.get("missed") or []), "optimistic_missed": len(missed)}


def agent_jar(path, directory):
    """`path` when it is a jar, else the agent inside the first plugin jar beneath it that carries
    one, taken out into `directory`; None when there is none."""
    if os.path.isfile(path):
        return path
    pattern = os.path.join(glob.escape(path), "**", "*.jar")
    for candidate in sorted(glob.glob(pattern, recursive=True)):
        try:
            with zipfile.ZipFile(candidate) as plugin:
                if PACKED_AGENT in plugin.namelist():
                    return plugin.extract(PACKED_AGENT, directory)
        except (OSError, zipfile.BadZipFile):
            continue
    return None


def agent_answers(rows, archive, agent=replay_decisions.AGENT_JAR):
    """What the agent decides in optimistic mode for each `(project, row, record)`, from the row's
    kept map and inputs: `{"included": tests, "full_run": whether the mode ran everything}`, or a
    string saying why it has no answer. Safe mode is asked too, and must give the record back."""
    work = tempfile.mkdtemp(prefix="yoriwake-optimistic-")
    asked = [(project, row) for project, row, _ in rows]
    try:
        jar = agent_jar(agent, work)
        if jar is None:
            return [f"no agent jar at {agent}"] * len(rows)
        safe, optimistic = (replay_decisions.decide(asked, jar, archive, inputs={MODE_INPUT: mode})
                            for mode in ("safe", "optimistic"))
    except (OSError, subprocess.CalledProcessError) as failure:
        return [f"the agent did not answer: {failure}"] * len(rows)
    finally:
        shutil.rmtree(work, ignore_errors=True)
    return [_answer(record, before[3], after[3], before[4] or after[4])
            for (_, _, record), before, after in zip(rows, safe, optimistic)]


def _answer(record, safe, optimistic, refusal):
    if refusal is not None:
        return refusal
    unasked = [test for test in record["rules"] if test not in optimistic]
    if unasked:
        return f"{len(unasked)} recorded tests could not be asked, such as {unasked[0]!r}"

    if FULL_RUN in safe.values():
        # Every row here narrowed, so the map or the inputs are not what that run read.
        return "the agent in safe mode runs every test, where the record narrowed"
    filtered = {test for test, rules in record["rules"].items() if not FILTER_KEEPS.isdisjoint(rules)}

    def included(verdicts):
        return filtered | {test for test, verdict in verdicts.items()
                           if verdict.startswith("included/")}

    drift = included(safe) ^ set(record["included"])
    if drift:
        return (f"the agent in safe mode decides {len(drift)} tests otherwise than the record, "
                f"such as {min(drift)}")
    return {"included": included(optimistic), "full_run": FULL_RUN in optimistic.values()}


def readable(files, archive):
    """`([(project, row, record)], problems, eligible)`: the eligible rows whose kept record holds
    and passes its self-check, why each other one is left out, and how many there were."""
    rows, problems, eligible_rows = [], [], 0
    for project, data in files:
        for row in data.get("mutations") or []:
            if not eligible(row):
                continue
            eligible_rows += 1
            if row.get("decision_mode") == "optimistic":
                # Its record is already the optimistic selection: no safe count to compare with.
                problem = "selected in optimistic mode"
            else:
                kept_path = (row.get("replay") or {}).get("decisions")
                decisions = run.read_kept_decisions(os.path.join(archive, kept_path)) \
                    if kept_path else None
                if not decisions or decisions.get("rules") is None:
                    problem = "no readable decision record"
                elif not row["replay"].get("map"):
                    problem = "no kept map"
                elif decisions["notes"].get(GRANULARITY_INPUT) == "true":
                    problem = "selected by whole classes"
                elif (len(decisions["included"]), len(decisions["rules"])) \
                        != (row.get("decision_included"), row.get("decision_rows")):
                    problem = ("the kept record holds other tests than the row counted, as when a "
                               "part of it is lost")
                else:
                    problem = self_check(row, decisions)
            if problem:
                problems.append(f"{named(project, row)}: {problem}")
            else:
                rows.append((project, row, decisions))
    return rows, problems, eligible_rows


def named(project, row):
    return f"{project} row {row.get('index')} ({row.get('target')})"


def evaluate(results_dir, archive, answers=agent_answers):
    """Every set over every eligible row, the judged set against the bar. `answers(rows, archive)`
    is the agent's, `agent_answers`."""
    per_set = {name: collections.defaultdict(lambda: [0, 0]) for name in SETS}
    gains = {name: [] for name in SETS}
    rows_out, joins, differs, runs = [], collections.Counter(), [], set()
    costs = collections.defaultdict(lambda: dict.fromkeys(COST_FIELDS, 0))
    files, commit = corpus(results_dir)
    rows, problems, eligible_rows = readable(files, archive)
    for (project, row, decisions), answer in zip(rows, answers(rows, archive) if rows else []):
        if isinstance(answer, str):
            problems.append(f"{named(project, row)}: {answer}")
            continue
        single = (row.get("map_task_facts") or {}).get("workers") == 1
        entry = {"project": project, "index": row.get("index"), "target": row.get("target"),
                 "kind": "replay" if row.get("kind") == "replay" else "mutation",
                 "single_jvm": single, "full_run": answer["full_run"],
                 "runner_unsaid": sum(1 for test in set(decisions["included"]) - answer["included"]
                                      if test.startswith(RUNNER_ENGINES)),
                 "decision_rows": row.get("decision_rows"),
                 "decision_included": row.get("decision_included")}
        for name, loosened in SETS.items():
            result = evaluate_row(row, decisions["rules"], loosened,
                                  answer if name == JUDGED else None)
            per_set[name][project][0] += result["at_risk"]
            per_set[name][project][1] += result["missed"]
            if single and result["gain"] is not None:
                gains[name].append(result["gain"])
            entry[name] = {k: result[k] for k in
                           ("at_risk", "missed", "missed_tests", "optimistic_included", "gain")}
            if name == JUDGED:
                joins.update(result["joins"])
        by_rules = kept(decisions["rules"], SETS[JUDGED])
        if by_rules != answer["included"]:
            differs.append({"project": project, "index": row.get("index"),
                            "target": row.get("target"), "full_run": answer["full_run"],
                            "agent": len(answer["included"]), "rule_lines": len(by_rules),
                            "tests": len(by_rules ^ answer["included"])})
        entry["cost"] = cost(row, entry[JUDGED], answer["full_run"])
        for field, value in entry["cost"].items():
            costs[project][field] += value
        runs.add(((row.get("ci") or {}).get("run")))
        rows_out.append(entry)
    pooled = {field: sum(c[field] for c in costs.values()) for field in COST_FIELDS}
    return {
        "plugin_commit": commit, "runs": sorted(runs - {None}), "judged": JUDGED,
        "eligible": eligible_rows, "undecided": len(problems), "problems": problems,
        "full_runs": pooled["full_runs"],
        "runner_unsaid": sum(entry["runner_unsaid"] for entry in rows_out),
        "differs": differs, "joins": dict(joins),
        "cost": {"per_project": dict(sorted(costs.items())), "pooled": pooled},
        "sets": {name: {**judge({p: tuple(v) for p, v in per_set[name].items()}, gains[name]),
                        "per_project": {p: {"at_risk": v[0], "missed": v[1]}
                                        for p, v in sorted(per_set[name].items())}}
                 for name in SETS},
        "rows": rows_out,
    }


def per_project_gain(report, name):
    by = collections.defaultdict(list)
    for row in report["rows"]:
        if row["single_jvm"] and row[name]["gain"] is not None:
            by[row["project"]].append(row[name]["gain"])
    return {p: (len(v), statistics.median(v)) for p, v in sorted(by.items())}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--results", required=True,
                        help="a sweep's merged shared-arm results directory")
    parser.add_argument("--archive", required=True,
                        help="where the rows' kept records resolve (their `replay.decisions` paths)")
    parser.add_argument("--agent", default=replay_decisions.AGENT_JAR,
                        help="the agent jar the sweep measured, or a directory holding the plugin "
                             "that carries it (default: %(default)s)")
    parser.add_argument("--out", default=REPORT)
    args = parser.parse_args(argv)
    report = evaluate(args.results, args.archive,
                      lambda rows, archive: agent_answers(rows, archive, args.agent))
    with open(args.out, "w", encoding="utf-8") as handle:
        json.dump(report, handle, indent=1, sort_keys=True)
    if report["problems"]:
        print(f"{report['undecided']} of {report['eligible']} rows could not be decided and are in "
              "no figure:", *report["problems"], sep="\n  ")
    print(f"plugin {report['plugin_commit']}, runs {report['runs'] or 'not recorded'}; "
          f"rows {len(report['rows'])}, joins {report['joins']}")
    print(f"{report['full_runs']} of {len(report['rows'])} rows ran every test")
    print(f"{report['runner_unsaid']} of the tests left out are JUnit 4 or TestNG tests, which their "
          "runner may run after all")
    print(f"{len(report['differs'])} rows where the agent and the rule lines select other tests:")
    for row in report["differs"]:
        print(f"  {row['project']} row {row['index']} ({row['target']}): agent {row['agent']}, "
              f"rule lines {row['rule_lines']}{', a full run' if row['full_run'] else ''}")
    print("\noptimistic mode's cost (tests: suite, safe, optimistic, left out; induced failures: "
          "all, default missed, optimistic missed):")
    for project, c in [*report["cost"]["per_project"].items(), ("pooled", report["cost"]["pooled"])]:
        share = f"{100 * c['left_out'] / c['safe']:.1f}%" if c["safe"] else "n/a"
        print(f"  {project}: {c['rows']} rows; {c['suite']}, {c['safe']}, {c['optimistic']}, "
              f"{c['left_out']} ({share} of safe); {c['induced']}, {c['default_missed']}, "
              f"{c['optimistic_missed']}")
    print()
    for name, result in report["sets"].items():
        mark = "JUDGED" if name == report["judged"] else "info"
        pooled = result["pooled"]
        print(f"{name} [{mark}]: at-risk {result['at_risk']}, missed {result['missed']}"
              f" ({100 * pooled:.2f}%)" if pooled is not None else f"{name} [{mark}]: no at-risk")
        print(f"  projects >=10 at-risk {len(result['projects_at_least_10'])}, median rate "
              f"{result['median_project_rate']}, over 5% {result['projects_over_5pct']}")
        gain = result["median_gain"]
        print(f"  single-JVM rows {result['gain_rows']}, median gain "
              f"{'n/a' if gain is None else f'{100 * gain:.1f} pp'}; checks {result['checks']}")
    judged = report["sets"][report["judged"]]
    print(f"\n{report['judged']}, the bar (information): "
          f"{'QUALIFIES' if judged['qualifies'] else 'DOES NOT QUALIFY'}"
          f"{'' if judged['measured'] else ' (unmeasured)'}")
    print(f"per-project gain, {report['judged']}: "
          f"{ {p: f'{n} rows {100 * g:.1f} pp' for p, (n, g) in per_project_gain(report, report['judged']).items()} }")
    if not report["problems"]:
        return 0
    return SOME_UNDECIDED if report["rows"] else NONE_DECIDED


if __name__ == "__main__":
    sys.exit(main())
