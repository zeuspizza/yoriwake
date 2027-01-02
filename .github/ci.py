"""The shell steps of a cross-OS job, in Python so they behave the same on every runner.

`find` does not exist on the Windows runner, and GNU and BSD `sed -i` disagree, so the steps live
here instead of in `verify.yml`.

`discard` removes earlier test results before a run on the same working tree: otherwise Gradle can
report the test task up to date and leave the previous run's results for the assertions to read.

    python .github/ci.py find-map samples/demo
    python .github/ci.py mutate samples/demo/src/main/java/dev/demo/Alpha.java
    python .github/ci.py restore samples/demo/src/main/java/dev/demo/Alpha.java
    python .github/ci.py mutate samples/demo/src/main/java/dev/demo/Epsilon.java
    python .github/ci.py discard samples/demo --map
    python .github/ci.py needs-checks <base-sha> <head-sha>
    python .github/ci.py touches-product <base-sha> <head-sha>
    python .github/ci.py scope <base-sha> <head-sha>
    python .github/ci.py narrows-guards <base-sha> <head-sha>
    python .github/ci.py documents-only <base-sha> <head-sha>
    python .github/ci.py doc-tests [--gradle] [-- gradle arguments]
    python .github/ci.py reuse-shards <earlier-artifacts> <out-dir> --run ID --head SHA --event E --workflow PATH --shards 3,6 --count 20
    python .github/ci.py changelog <base-sha> <head-sha>
    python .github/ci.py reverts <base-sha> <head-sha>
    python .github/ci.py changelog-join
    python .github/ci.py rerun-on-download-failure -- ./gradlew build --console=plain
    python .github/ci.py list-test-kit-homes plugin/build/tmp
    python .github/ci.py seed-maven-repo maven/build/functional-m2 ~/.m2/yoriwake-seed-1
    python .github/ci.py gradle-seed ~/.gradle-seed listings/*/test-kit-homes.txt --gradle 8.14
    python .github/ci.py gradle-seed-size ~/.gradle-seed
    python .github/ci.py central-mirror
    python .github/ci.py download-dependencies all
    python .github/ci.py codeql-exclude sarif-results/actions.sarif
"""

import argparse
import ast
import http.client
import json
import os
import random
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request

# The mutation the cross-OS check applies: Alpha.twice doubles, so tripling breaks exactly the two
# tests that assert on it and nothing else. `assert_selection.py` names those two tests, so the two
# files agree on one edit and must keep agreeing -- change this pair together or the job asserts
# against a mutation that did not happen.
MUTATION = ("return n * 2;", "return n * 3;")

# The second, for a class reached only by name: renaming Epsilon's `label` breaks the one test that
# compares its methods with `registry.yaml`, and no bytecode reference leads to it.
EPSILON_MUTATION = ("public String label()", "public String name()")

MUTATIONS = {"Alpha.java": MUTATION, "Epsilon.java": EPSILON_MUTATION}


def mutation_for(path):
    """The mutation for a source file, by its name; refuses a file that has none."""
    name = os.path.basename(path)
    if name not in MUTATIONS:
        raise SystemExit(f"refusing: no mutation is defined for {name}; known: {sorted(MUTATIONS)}")
    return MUTATIONS[name]

MAP_FILE = "coverage.tsv"

# The decision record and its per-writer parts, `decisions.tsv.<pid>-<start>-<writer>.part`.
DECISIONS_FILE = "decisions.tsv"


def temurin_version(installed, runtime, published):
    """The name setup-java installs the JDK a capture reported as `installed` by, among Temurin's
    `published` releases as (name, OpenJDK version) pairs: the release whose OpenJDK version is
    the JDK's own `runtime` version (`21.0.13.1+2-LTS` is published as `21.0.13+100000002.0.LTS`,
    which setup-java reports as `21.0.13+2`), else the name of the same build (`21.0.13+9` and
    `21.0.13+9.0` as `21.0.13+9.0.LTS`). setup-java only takes a version with a build number when
    it equals a published name, and a map selected against on another build runs every test, so
    no other build stands in. With no published name for it, `installed` without a trailing `.0`."""
    version = installed[:-2] if re.search(r"\+\d+\.0$", installed) else installed
    return next((name for name, openjdk in published if runtime and openjdk == runtime),
                next((name for name, _ in published if name == version or name.startswith(version + ".")),
                     version))


def java_runtime_version():
    """The runtime version of the JDK at `JAVA_HOME` (`21.0.13.1+2-LTS`), or None."""
    java = os.path.join(os.environ.get("JAVA_HOME", ""), "bin", "java")
    try:
        said = subprocess.run([java, "-XshowSettings:properties", "-version"], capture_output=True,
                              text=True, timeout=60).stderr
    except OSError:
        return None
    found = re.search(r"^\s*java\.runtime\.version = (\S+)", said, re.MULTILINE)
    return found.group(1) if found else None


def temurin_releases(installed):
    """Temurin's GA releases of the patch release `installed` belongs to, as (name, OpenJDK
    version) pairs; empty when Adoptium cannot be asked."""
    patch = installed.split("+")[0]
    numbers = patch.split(".")
    if len(numbers) != 3 or not all(n.isdigit() for n in numbers):
        return []
    upper = f"{numbers[0]}.{numbers[1]}.{int(numbers[2]) + 1}"
    url = ("https://api.adoptium.net/v3/info/release_versions?release_type=ga&page_size=50"
           f"&version=%5B{patch}%2C{upper}%29")
    try:
        # Adoptium refuses urllib's default user agent.
        request = urllib.request.Request(url, headers={"User-Agent": "yoriwake-ci"})
        with urllib.request.urlopen(request, timeout=30) as response:
            return [(v["semver"], v["openjdk_version"]) for v in json.load(response)["versions"]]
    except (OSError, ValueError, KeyError, TypeError):
        return []


def find_map(project_dir):
    """Every map directory under a project, newest first.

    One directory per test task, named `<task>-<hash>`, so the name cannot be predicted from the
    project -- which is why the workflow shelled out to `find` for it.
    """
    root = os.path.join(project_dir, ".gradle", "yoriwake")
    found = []
    for dirpath, _, filenames in os.walk(root):
        if MAP_FILE in filenames:
            found.append(dirpath)
    found.sort(key=lambda path: os.path.getmtime(path), reverse=True)
    return found


def records(map_dir):
    """Lines in a map, so a caller can say how much it holds rather than that it exists."""
    with open(os.path.join(map_dir, MAP_FILE), encoding="utf-8", errors="replace") as handle:
        return sum(1 for line in handle if line.strip())


def edit(path, old, new):
    """Replace `old` with `new`, and fail when it is absent.

    `sed` exits 0 when its pattern matches nothing, so a mutation step that silently did nothing
    left a job asserting against an unmutated tree -- which reports every test as "ran but did not
    fail" rather than as a broken step.
    """
    # Bytes kept as they are, line endings included: on Windows, text mode would write CRLF into an
    # LF checkout, and the restored file would differ from the commit after all.
    with open(path, encoding="utf-8", newline="") as handle:
        before = handle.read()
    if old not in before:
        raise SystemExit(f"refusing: {path} does not contain {old!r}, so the edit would be silent")
    with open(path, "w", encoding="utf-8", newline="") as handle:
        handle.write(before.replace(old, new, 1))


def discard_results(project_dir, drop_map=False):
    """Remove what a previous step left behind, so this step's evidence is its own.

    Test results and decision records always: a round whose run wrote no record must not be judged
    by the previous round's. The map only when asked: a selecting step reads the map the capturing
    step wrote, and deleting it there would delete the thing under test.
    """
    removed = []
    results = os.path.join(project_dir, "build", "test-results")
    if os.path.isdir(results):
        shutil.rmtree(results)
        removed.append(results)
    for dirpath, _, filenames in os.walk(os.path.join(project_dir, ".gradle", "yoriwake")):
        for name in filenames:
            if name.startswith(DECISIONS_FILE):
                os.remove(os.path.join(dirpath, name))
                removed.append(os.path.join(dirpath, name))
    if drop_map:
        maps = os.path.join(project_dir, ".gradle", "yoriwake")
        if os.path.isdir(maps):
            shutil.rmtree(maps)
            removed.append(maps)
    return removed


# Images a page under `docs/` shows. Any other file there may be data or a script.
DOCUMENT_IMAGES = (".svg", ".gif", ".png", ".jpg", ".webp")


def is_documentation(path):
    """Top-level Markdown, `llms.txt`, a changelog fragment, Markdown or an image under `docs/`, or
    Markdown under `integrations/`: nothing a build of the shipped files reads. A Markdown file
    anywhere else may be a resource or a test's input, and any file in doubt is not a document."""
    if not path or any(ord(c) < 0x20 or ord(c) == 0x7f for c in path):
        return False
    if "/" not in path:
        return path.endswith(".md") or path == "llms.txt"
    if path.startswith("docs/"):
        return path.endswith((".md",) + DOCUMENT_IMAGES)
    if path.startswith("integrations/"):
        return path.endswith(".md")
    return path.startswith("changelog.d/") and path.count("/") == 1 and path.endswith(".md")


# The documents a check reads. test_ci.py finds each reader in the code and fails when one is missing
# here, or listed and no longer read.
#
# What the unit tests compare with the code: the names, flags, tokens and printed lines these quote.
# No functional suite reads one.
CHECKED_DOCS = {"docs/contract.md", "docs/commands.md", "docs/getting-started.md", "docs/reference.md", "llms.txt",
                "integrations/agent-plugin/skills/tests/SKILL.md", "integrations/recipes/rules.md"}
# What test_ci.py alone reads: the README's coverage badge, SECURITY.md's key fingerprint.
CI_DOCS = {"README.md", "SECURITY.md"}
# The tests that read a document, by the task or script that runs them: a change to documents alone
# runs these and no other test (doc-tests).
DOC_TEST_CLASSES = {
    ":plugin:test": ("ReferenceTest", "SettingsCatalogTest", "PublishedTokensTest", "LastRunTest"),
    ":agent:test": ("AgentContractTest",),
    ":mcp:test": ("IntegrationsTest",),
}
DOC_TEST_CASES = ("case_security_names_the_release_key", "case_the_reference_table_and_the_matrix_cells_agree",
                  "case_the_coverage_badge_states_the_gates_minimums")
DOC_TEST_SCRIPTS = ("scripts/test_same_build.py",)


def documents_only(paths):
    """Whether a change to `paths` is one to documents alone. No paths is no answer, so it is not."""
    paths = [path for path in paths if path.strip()]
    return bool(paths) and all(map(is_documentation, paths))


def needs_checks(paths):
    """Whether a change to `paths` needs any check that reads files: anything but a document, or a
    document a check reads. No paths is an answer nobody could give, so it needs them: the wrong
    "no" skips every check, and GitHub counts a skipped required check as passing."""
    return not documents_only(paths) or any(path in CHECKED_DOCS | CI_DOCS for path in paths)


def doc_tests(gradle_only=False, arguments=(), run=None, call=subprocess.call):
    """Runs every test that reads a document, and returns 0 when each passed. Every part runs, so one
    failure does not hide another."""
    run = run or rerun_on_download_failure
    build = ["./gradlew"]
    for task, classes in DOC_TEST_CLASSES.items():
        build += [task] + [part for name in classes for part in ("--tests", f"*.{name}")]
    failed = [run(build + ["--continue", "--console=plain", *arguments])]
    if not gradle_only:
        failed.append(call([sys.executable, ".github/test_ci.py", *DOC_TEST_CASES]))
        failed += [call([sys.executable, script]) for script in DOC_TEST_SCRIPTS]
    return 1 if any(failed) else 0


# The sources a pull request must pass every guard for: what the plugin, the Maven extension, the
# agent, the MCP server, which both plugins carry, and the PIT plugin ship.
PRODUCT_SOURCES = (
    "plugin/src/main/", "core/src/main/", "agent/src/main/", "maven/src/main/", "mcp/src/main/",
    "pitest/src/main/",
)


def touches_product(paths):
    """Whether a change to `paths` reaches the shipped sources, so every guard must run. No paths
    is an answer nobody could give, so it does: the wrong "no" leaves the change to fast mode."""
    paths = [path for path in paths if path.strip()]
    return not paths or any(path.startswith(PRODUCT_SOURCES) for path in paths)


# What verify.yml's jobs need, by the paths a pull request changes. An allowlist: a path no list
# names runs everything, so a file added later is checked until someone lists it.
#
# No product suite reads these: the benchmark, the guard harness, the docs site's files, and the
# workflows and scripts verify.yml does not run. test_ci.py is the exception among those it runs, since the one step that
# runs it, like the workflows' lint beside it, runs on every change that is not docs only.
NO_SUITE_READS_PREFIXES = ("bench/",)
NO_SUITE_READS_FILES = {"scripts/prove_guards.py", "scripts/test_prove_guards.py", "scripts/guard_costs.py",
                        "scripts/guard_costs.json", "scripts/test_guard_costs.py", ".github/test_ci.py",
                        "_config.yml"}
VERIFY_READS = {".github/workflows/verify.yml", ".github/ci.py", ".github/assert_selection.py", ".github/try_done_check.py",
                ".github/functional_shards.py", ".github/functional-shards.json", ".github/run_summary.py",
                ".github/run_warnings.py", ".github/recorded-warnings.txt",
                ".github/check_release_signing.sh", ".github/progress.init.gradle",
                ".github/pin_dependencies.py", ".github/central-mirror.init.gradle"}
# The Maven suite compiles the Gradle plugin's break-suite verdicts (maven/build.gradle.kts), so a
# change to them is not the plugin's alone.
PLUGIN_SHARED_WITH_MAVEN = ("plugin/src/functionalTest/kotlin/io/github/zeuspizza/yoriwake/gradle/breaking/verdict/",)


# The check that a build with yoriwake does what it does without it: its own job and the unit build
# read these, no functional suite.
SAME_BUILD_PREFIXES = ("fixtures/same-build/", "scripts/same_build.py", "scripts/test_same_build.py")


def no_suite_reads(path):
    return (path.startswith(NO_SUITE_READS_PREFIXES) or path in NO_SUITE_READS_FILES
            or (path.startswith(".github/") and path not in VERIFY_READS))


# Which shard runs each functional class of either module.
FUNCTIONAL_SHARD_TABLE = ".github/functional-shards.json"


def scope(paths, table_modules=None):
    """Which of verify.yml's job groups a change to `paths` needs: `unit` (the Gradle build),
    `maven` (the Maven suite's shards) and `gradle` (the Gradle functional suites, the map jobs and
    the coverage gate). Documents alone need none (`needs_doc_tests`); a change only to paths no suite
    reads needs none; a document the unit tests read beside other files, or a file of the same-build
    check, needs `unit`; one to `maven/`, `pitest/` or `plugin/` besides
    those needs its own, and one to the shard table that of `table_modules`, the modules whose
    entries it changes; anything else, a table change with no such module, or no paths, needs all."""
    paths = [path for path in paths if path.strip()]
    if not paths:
        return {"unit": True, "maven": True, "gradle": True}
    answer = {"unit": False, "maven": False, "gradle": False}
    if documents_only(paths):
        return answer
    for path in paths:
        if path in CHECKED_DOCS or path.startswith(SAME_BUILD_PREFIXES):
            answer.update(unit=True)
        elif is_documentation(path) or no_suite_reads(path):
            continue
        # The Maven suite runs PIT with the plugin `pitest/` builds.
        elif path.startswith(("maven/", "pitest/")):
            answer.update(unit=True, maven=True)
        elif path.startswith("plugin/") and not path.startswith(PLUGIN_SHARED_WITH_MAVEN):
            answer.update(unit=True, gradle=True)
        elif path == FUNCTIONAL_SHARD_TABLE and table_modules:
            answer.update({"maven" if module == "maven" else "gradle": True for module in table_modules}, unit=True)
        else:
            return {"unit": True, "maven": True, "gradle": True}
    return answer


def needs_doc_tests(paths):
    """Whether a change to `paths` needs `doc_tests` and no job group: documents alone, one of which a
    Gradle test reads. With any other file the groups that file needs run, and those tests in `unit`."""
    return documents_only(paths) and any(path in CHECKED_DOCS for path in paths)


def shard_table_modules(base, head, cwd=None):
    """The modules whose shard table entries a pull request changes, or None when the table cannot be
    read on both sides."""
    try:
        merge_base = _git(["merge-base", base, head], cwd).strip()
        before, after = (json.loads(_git(["show", f"{commit}:{FUNCTIONAL_SHARD_TABLE}"], cwd))
                         for commit in (merge_base, head))
        return {suite.split("/", 1)[0] for suite in before.keys() | after.keys()
                if before.get(suite) != after.get(suite)}
    except (OSError, subprocess.CalledProcessError, ValueError, AttributeError):
        return None


# What runs and judges the guards, the modules they import included, and this script, which picks
# them: no guard mutates it, so a change to it keeps fast mode, or every guard on the shipped sources.
GUARD_MACHINERY = {"scripts/prove_guards.py", "scripts/guard_costs.py", "scripts/guard_costs.json",
                   ".github/guard_shards.py", ".github/workflows/guards.yml", "bench/checkout.py",
                   "bench/progress.py", ".github/ci.py"}
GUARD_HARNESS = "scripts/prove_guards.py"
# Machinery that is data to a narrowed run: the costs only balance the shards, and the check still
# requires every selected guard to fire in exactly one.
GUARD_DATA = {"scripts/guard_costs.json"}


def narrows_guards(paths, catalog_only=False):
    """Whether a pull request's guards job may run only the guards its change selects, without fast
    mode or every guard: a change that leaves the guard machinery alone and reaches the shipped
    sources (every guard runs daily on main) or no suite verify.yml runs, as documents alone do: they
    can only turn a guard on one of them or one whose suite reads one. An edit to the harness's catalog alone (`catalog_only`) leaves it alone:
    `--changed` selects each guard whose entry it adds or edits. No paths runs fast mode."""
    paths = [path for path in paths if path.strip()]
    data = GUARD_DATA | ({GUARD_HARNESS} if catalog_only else set())
    return (bool(paths) and needs_checks(paths)
            and (touches_product(paths) or not any(scope(paths).values()))
            and not any(path in GUARD_MACHINERY and path not in data for path in paths))


def harness_code(text):
    """The guard harness's source without its catalog, as a comparable string. The catalog is the
    guards (`MUTATIONS`) and the UPPERCASE texts they name (target paths, fragments); any other
    assignment (a suite list, a filter, a count) is how the guards run or are selected, and stays
    code."""
    tree = ast.parse(text)
    named = set()
    for node in tree.body:
        if _assigned(node) == ["MUTATIONS"]:
            named = {n.id for n in ast.walk(node.value) if isinstance(n, ast.Name)}
    tree.body = [node for node in tree.body
                 if not (_assigned(node) == ["MUTATIONS"]
                         or (_assigned(node) and set(_assigned(node)) <= named and _text(node.value)))]
    return ast.dump(tree)


def _assigned(node):
    """The names a top-level assignment binds, or [] for anything else or any other target."""
    targets = node.targets if isinstance(node, ast.Assign) else [node.target] if isinstance(node, ast.AnnAssign) else []
    if not all(isinstance(t, ast.Name) and t.id.isupper() for t in targets):
        return []
    return [t.id for t in targets]


def _text(node):
    if isinstance(node, ast.Constant):
        return isinstance(node.value, str)
    if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Add):
        return _text(node.left) and _text(node.right)
    return isinstance(node, (ast.Name, ast.JoinedStr))


def catalog_only(base, head, cwd=None):
    """Whether a pull request changes the guard harness in its catalog alone. Any doubt (no merge
    base, the file added or removed, a syntax error) is no."""
    try:
        merge_base = _git(["merge-base", base, head], cwd).strip()
        return (harness_code(_git(["show", f"{merge_base}:{GUARD_HARNESS}"], cwd))
                == harness_code(_git(["show", f"{head}:{GUARD_HARNESS}"], cwd)))
    except (OSError, subprocess.CalledProcessError, SyntaxError, ValueError, UnicodeDecodeError):
        return False


def changed_paths(base, head, cwd=None):
    """The paths a pull request changes, or None when git cannot say."""
    try:
        # No renames: a code file moved into docs/ would be listed under its new name only, and pass
        # as docs. NUL-separated, so a quoted name never reaches the rule.
        done = subprocess.run(["git", "diff", "--no-renames", "--name-only", "-z", f"{base}...{head}"],
                              capture_output=True, text=True, check=True, cwd=cwd)
    except (OSError, subprocess.CalledProcessError):
        return None
    return done.stdout.split("\0")


GUARDS_WORKFLOW = ".github/workflows/guards.yml"
WORKFLOWS_DIR = ".github/workflows/"
# What the `ci` suite's guards alone read, the documents test_ci.py reads included: a change to one
# runs again the shards that hold such a guard, no other.
def ci_suite_alone_reads(path):
    return path.startswith(WORKFLOWS_DIR) or path in CI_DOCS


COMMIT = re.compile(r"[0-9a-f]{40}")
SHARD_RESULTS = "full.json"
# Where each shard's results say the guards in them ran: the run and the commit.
SHARD_SOURCE = "source.json"


def shard_dir(count, index):
    return f"guards-every-{index}-of-{count}"


def reused_shard_problem(result, index, count):
    """Why an earlier run's every-guard shard cannot stand in for this run's, or None."""
    if result is None:
        return f"shard {index} of {count} left no results"
    if result.get("shard") != f"{index}/{count}":
        return f"shard {index} of {count} says it is shard {result.get('shard')}"
    if result.get("mode") != "full" or result.get("changed") or result.get("guard"):
        return f"shard {index} of {count} did not run every guard"
    if result.get("refused"):
        return f"shard {index} of {count} refused: {result['refused']}"
    unproved = [guard["label"] for guard in result.get("guards", []) if guard.get("outcome") != "fired"]
    if unproved:
        return f"shard {index} of {count}: {unproved[0]} did not fire"
    return None


def shards_to_run(named, count, changed, ci_holders):
    """The shards a dispatch runs, and why it runs more than it named (None when it does not).

    `changed` maps each shard not named to the paths changed since the commit its earlier result
    was proved at. That result stands only when every such path is a document no check reads, by
    `needs_checks`' rule, or one only the `ci` suite reads: anything else may change a verdict, so every
    shard runs. The `ci` suite's guards read the workflows, the README and SECURITY.md, so a shard holding one (`ci_holders`)
    runs again when either changed. A change to guards.yml's own setup is not seen here: a kept
    shard ran under the earlier one."""
    everything = list(range(1, count + 1))
    if not named or any(index not in everything for index in named):
        return everything, f"the shards to run, {sorted(named)}, are not among 1 to {count}"
    run = set(named)
    for index in everything:
        if index in run:
            continue
        paths = [path for path in changed[index] if path.strip()]
        code = [path for path in paths if needs_checks([path]) and not ci_suite_alone_reads(path)]
        if code:
            return everything, f"{code[0]} changed since shard {index}'s earlier result"
        if index in ci_holders and any(map(ci_suite_alone_reads, paths)):
            run.add(index)
    return sorted(run), None


def _diff(since, head="HEAD"):
    """The paths that differ between two commits, or None when git cannot say. Both ways: an
    earlier result proved on a branch this head does not contain differs by that branch's changes."""
    try:
        done = subprocess.run(["git", "diff", "--no-renames", "--name-only", "-z", "--end-of-options", since, head],
                              capture_output=True, text=True, check=True)
    except (OSError, subprocess.CalledProcessError):
        return None
    return done.stdout.split("\0")


def _ci_holders(count):
    """The shards of every guard that hold a `ci` suite guard, as this head partitions them."""
    sys.path.insert(0, os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "scripts"))
    import prove_guards
    shards, _loads = prove_guards.partition(prove_guards.MUTATIONS, count)
    return {index + 1 for index, shard in enumerate(shards) if any(m[4] is prove_guards.ci_suite for m in shard)}


def _read_json(path):
    try:
        with open(path, encoding="utf-8") as handle:
            return json.load(handle)
    except (OSError, ValueError):
        return None


def reuse_shards(earlier, out, run, head, event, workflow, named, count, diff=_diff, ci_holders=_ci_holders):
    """The shards to run, and why every one runs (None when the named ones are enough). When the
    earlier run's other shards stand, each is copied to `out` with the run and commit its guards
    ran at: from its joined results when that run itself took shards from another."""
    everything = list(range(1, count + 1))
    if not str(run).isdigit():
        return everything, "no earlier run to take shards from"
    if workflow != GUARDS_WORKFLOW or event != "workflow_dispatch":
        return everything, f"run {run} is not a dispatch of {GUARDS_WORKFLOW} ({event or '?'}, {workflow or '?'})"
    if not COMMIT.fullmatch(head or ""):
        return everything, f"run {run}'s commit could not be read"
    found = {}
    for index in everything:
        if index in named:
            continue
        joined = os.path.join(earlier, "guards-joined", shard_dir(count, index))
        path = joined if os.path.isdir(joined) else os.path.join(earlier, shard_dir(count, index))
        problem = reused_shard_problem(_read_json(os.path.join(path, SHARD_RESULTS)), index, count)
        if problem:
            return everything, f"run {run}: {problem}"
        source = _read_json(os.path.join(path, SHARD_SOURCE)) or {"run": int(run), "head": head}
        # A shard of the run itself must say it is that run's, at the commit the API gives for it;
        # one it kept from an earlier run names that run, and its commit must at least be one.
        own = path != joined
        if (not isinstance(source, dict) or not isinstance(source.get("run"), int)
                or not COMMIT.fullmatch(str(source.get("head", "")))
                or (own and (source["run"], source["head"]) != (int(run), head))):
            return everything, f"shard {index}'s run and commit are not run {run}'s: {source}"
        paths = diff(source["head"])
        if paths is None:
            return everything, f"shard {index}'s commit {source['head']} cannot be compared with this one"
        found[index] = (path, source, paths)
    shards, why = shards_to_run(named, count, {i: f[2] for i, f in found.items()}, ci_holders(count))
    if why:
        return shards, why
    for index, (path, source, _paths) in found.items():
        if index in shards:
            continue
        target = os.path.join(out, shard_dir(count, index))
        shutil.copytree(path, target)
        with open(os.path.join(target, SHARD_SOURCE), "w", encoding="utf-8") as handle:
            json.dump(source, handle)
    return shards, None


def parse_shards(text):
    """`3,6` as [3, 6]; anything else as no shard."""
    parts = [part.strip() for part in (text or "").split(",")]
    return [int(part) for part in parts] if all(part.isdigit() for part in parts) else []


# Each verify.yml job by id: its name, as GitHub lists the job (a shard's with its matrix
# expression), and the `changes` answer its `if` reads. A push to main takes an answer from a pull
# request's run only when every job reading it succeeded there. `build` reads `code`: it succeeds
# with its Gradle steps skipped, so it proves nothing about `unit`.
VERIFY_JOBS = {
    "build": ("unit and agent suites (build)", "code"),
    "maven-shard": ("functional on Maven (shard ${{ matrix.shard }}/6)", "maven"),
    "maven": ("unit and agent suites", "code"),
    "functional-shard": ("functional on Gradle 8.14 (shard ${{ matrix.shard }}/8)", "gradle"),
    "functional": ("functional on Gradle 8.14", "gradle"),
    "functional-gradle9-shard": ("functional on Gradle 9 (shard ${{ matrix.shard }}/8)", "gradle"),
    "functional-gradle9": ("functional on Gradle 9", "gradle"),
    # Push only, after the shards; under `gradle` a pull request's skipped job would keep a push
    # from reusing its shards.
    "gradle-seed": ("seed the fixture builds' dependencies", "code"),
    "coverage": ("coverage gate", "gradle"),
    "capture": ("build a map", "gradle"),
    "select": ("select on another machine", "gradle"),
    "select-on-windows": ("select on windows, against a map captured on linux", "gradle"),
    "capture-on-windows": ("build a map on windows", "gradle"),
    "select-on-windows-from-windows": ("select on windows, against a map captured on windows", "gradle"),
    "select-on-linux": ("select on linux, against a map captured on windows", "gradle"),
    "build-windows": ("unit and agent suites on windows", "unit"),
    "same-build": ("the same build with and without yoriwake", "unit"),
    "run-summary": ("run summary", "code"),
}
REUSABLE = ("unit", "maven", "gradle")
SHARD_NAME = re.compile(r"\(shard \$\{\{ matrix\.shard \}\}/(\d+)\)")
# What verify.yml's `changes` job prints of the tree its checkout holds: on a pull request, the
# head merged with the base of that moment, which is what the run tested.
TESTED_TREE = re.compile(r"^(?:\S+ )?tested tree ([0-9a-f]{40})\s*$", re.M)


def verify_job_names(answer):
    """The names GitHub lists for the jobs reading `answer`, each shard under its own."""
    names = set()
    for name, reads in VERIFY_JOBS.values():
        if reads != answer:
            continue
        shards = SHARD_NAME.search(name)
        if not shards:
            names.add(name)
            continue
        count = int(shards.group(1))
        names |= {SHARD_NAME.sub(f"(shard {index}/{count})", name) for index in range(1, count + 1)}
    return names


def tested_tree(log):
    """The tree a `changes` job's log says its checkout held, or None when it does not say once."""
    found = set(TESTED_TREE.findall(log or ""))
    return found.pop() if len(found) == 1 else None


RUN_SUMMARY = "run summary"


def reuse_on_push(sha, tree, pulls, runs, jobs, log):
    """Which of `unit`, `maven` and `gradle` a push of `sha` (whose tree is `tree`) still needs, and
    why, in one line. An answer is taken from a pull request's run only when that pull request
    merged as `sha`, the newest verify run of its head passed (or failed in its run summary alone)
    having tested `tree`, and every job
    reading the answer succeeded in it; anything else, or an answer GitHub did not give (None),
    runs everything. `pulls`, `runs` and `jobs` are the API's JSON, `log` the run's `changes` log."""
    def everything(why):
        return {"unit": True, "maven": True, "gradle": True}, f"nothing reused: {why}"

    if not COMMIT.fullmatch(sha or "") or not COMMIT.fullmatch(tree or ""):
        return everything("the pushed commit or its tree could not be read")
    if not isinstance(pulls, list):
        return everything(f"GitHub did not say which pull request merged as {sha[:8]}")
    merged = [pull for pull in pulls if isinstance(pull, dict) and pull.get("merge_commit_sha") == sha
              and pull.get("merged_at")]
    if len(merged) != 1:
        return everything(f"{len(merged)} pull requests merged as {sha[:8]}")
    number, head = merged[0].get("number"), (merged[0].get("head") or {}).get("sha")
    if not COMMIT.fullmatch(str(head or "")):
        return everything(f"pull request #{number}'s head could not be read")
    listed = runs.get("workflow_runs") if isinstance(runs, dict) else None
    found = [run for run in listed or [] if isinstance(run, dict)
             and run.get("head_sha") == head and run.get("event") == "pull_request"]
    if not found:
        return everything(f"no verify run of pull request #{number}'s head {head[:8]}")
    # The newest run says what a re-run or a superseding push concluded; an older green one does not.
    run = max(found, key=lambda run: (str(run.get("created_at") or ""), run.get("id") or 0))
    name = f"run {run.get('id')}"
    if run.get("status") != "completed" or run.get("conclusion") not in ("success", "failure"):
        return everything(f"{name} of pull request #{number} is {run.get('status')}, {run.get('conclusion')}")
    # A pull request's run tests its head merged with the base of that moment, which the head's
    # own tree, and so this push's, need not be.
    if tested_tree(log) != tree:
        return everything(f"{name} of pull request #{number} did not say it tested this tree")
    listed = jobs.get("jobs") if isinstance(jobs, dict) else None
    if not isinstance(listed, list) or jobs.get("total_count") != len(listed) or any(
            not isinstance(job, dict) or job.get("run_id") != run.get("id") for job in listed):
        return everything(f"{name}'s jobs could not be read")
    concluded = {}
    for job in listed:
        concluded.setdefault(job.get("name"), set()).add(job.get("conclusion"))
    # The run summary fails on a warning nobody recorded, which says nothing against the suites.
    failed = {job for job, ends in concluded.items() if ends - {"success", "skipped"}}
    if run.get("conclusion") != "success" and failed != {RUN_SUMMARY}:
        return everything(f"{name} of pull request #{number} is {run.get('status')}, {run.get('conclusion')}")
    answer = {group: not all(concluded.get(job) == {"success"} for job in verify_job_names(group))
              for group in REUSABLE}
    # The coverage gate reads the unit build's data, and a Maven change runs the unit build, as in scope.
    if answer["maven"] or answer["gradle"]:
        answer["unit"] = True
    taken = [group for group in REUSABLE if not answer[group]]
    link = f"[{name}]({run.get('html_url')})" if run.get("html_url") else name
    if not taken:
        return answer, f"nothing reused: {link} of pull request #{number} proved no group"
    return answer, (f"reused {link} of pull request #{number} at {head[:8]}, which tested this tree: "
                    f"{', '.join(taken)} not run again")


def _is_ancestor(commit, head):
    try:
        return subprocess.run(["git", "merge-base", "--is-ancestor", commit, head],
                              capture_output=True).returncode == 0
    except OSError:
        return False


def documents_since_proved(sha, runs, ancestor=_is_ancestor, diff=_diff):
    """What a push of `sha` to main still needs when only documents changed since the last commit a
    verify run proved there, and why, in one line; None when that cannot be said.

    `runs` is the API's list of verify's green push runs on main. The commit compared with is the
    newest one's that `sha` contains, never `sha`'s parent: a newer push cancels an older one's run,
    so the parent's code may have been tested by nothing. A green run proved its whole tree, by its
    own jobs, by the pull request's run it reused, or by the green run it stands on in turn."""
    listed = runs.get("workflow_runs") if isinstance(runs, dict) else None
    if not isinstance(listed, list) or not COMMIT.fullmatch(sha or ""):
        return None
    green = [run for run in listed if isinstance(run, dict) and run.get("event") == "push"
             and run.get("head_branch") == "main" and run.get("status") == "completed"
             and run.get("conclusion") == "success" and COMMIT.fullmatch(str(run.get("head_sha") or ""))]
    green.sort(key=lambda run: (str(run.get("created_at") or ""), run.get("id") or 0), reverse=True)
    proved = next((run for run in green if ancestor(run["head_sha"], sha)), None)
    paths = diff(proved["head_sha"], sha) if proved else None
    if paths is None or not documents_only(paths):
        return None
    name = f"run {proved.get('id')}"
    link = f"[{name}]({proved['html_url']})" if proved.get("html_url") else name
    return dict(scope(paths), docs=needs_doc_tests(paths)), (f"only documents changed since {proved['head_sha'][:8]}, which {link} proved on main: "
                          "the tests that read one run, the suites do not run again")


CHANGELOG = "CHANGELOG.md"
VERSION_HEADING = re.compile(r"^## \[([^\]]+)\]")
LINK_REFERENCE = re.compile(r"^\[[^\]]+\]:\s")
HUNK = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,\d+)? @@")


def _git(args, cwd):
    # Bytes, decoded without newline translation: git numbers lines by "\n" alone, and a carriage
    # return or line separator read as a break would shift every later line off git's numbering.
    done = subprocess.run(["git", *args], capture_output=True, check=True, cwd=cwd)
    return done.stdout.decode("utf-8")


def changelog_change(base, head, cwd=None):
    """The changelog at the merge base, at `head`, and the numbers of the lines `head` added; None
    when git cannot say. A changelog absent on either side reads as empty."""
    # From the repository's top, wherever the command runs: a relative pathspec in a subdirectory
    # names no file, and an absent changelog passes.
    path = f":(top){CHANGELOG}"
    try:
        merge_base = _git(["merge-base", base, head], cwd).strip()

        def text_at(rev):
            if not _git(["ls-tree", "--name-only", rev, "--", path], cwd).strip():
                return ""
            return _git(["show", f"{rev}:{CHANGELOG}"], cwd)

        before, after = text_at(merge_base), text_at(head)
        diff = _git(["diff", "--unified=0", "--no-renames", f"{merge_base}..{head}", "--", path], cwd)
    except (OSError, subprocess.CalledProcessError, UnicodeDecodeError):
        return None
    added = []
    line = None
    for row in diff.split("\n"):
        hunk = HUNK.match(row)
        if hunk:
            line = int(hunk.group(1))
        elif line is not None and row.startswith("+"):
            added.append(line)
            line += 1
    return before, after, added


def changelog_problems(before, after, added):
    """Each added line that sits under a version already released before the change, or under
    `## [Unreleased]`, whose entries come from fragments in changelog.d/ alone.

    A line belongs to the nearest `## ` heading above it, the heading to its own section. A version
    the change itself adds is a release entry and passes: the release commit joins the fragments
    and renames Unreleased to its version in one change, so its lines land under that new version,
    and a patch's section on main is a new version too. So do the preamble, link references, blank
    lines and the `## [Unreleased]` heading itself, which carry no entry. A released version whose
    heading is gone was renamed, which no added line can show: the renamed heading opens a section
    of its own. A line already under Unreleased before the change is not new, wherever git's diff
    places it: moving one section of Unreleased into a patch's section can show the sections left
    behind as removed and added again."""
    def unreleased(text):
        kept, inside = [], False
        for row in text.split("\n"):
            heading = VERSION_HEADING.match(row)
            if heading:
                inside = heading.group(1) == "Unreleased"
            elif inside:
                kept.append(row)
        return kept

    already = {}
    for row in unreleased(before):
        already[row] = already.get(row, 0) + 1
    for row in unreleased(after):
        already[row] = already.get(row, 0) - 1
    released = {match.group(1) for match in map(VERSION_HEADING.match, before.split("\n")) if match}
    released.discard("Unreleased")
    lines = after.split("\n")
    headed = {match.group(1) for match in map(VERSION_HEADING.match, lines) if match}
    problems = [f"{CHANGELOG}: the heading of [{version}], released before this change, is gone"
                for version in sorted(released - headed)] if after else []
    for number in added:
        text = lines[number - 1]
        if not text.strip() or LINK_REFERENCE.match(text):
            continue
        version = next((match.group(1) for match in map(VERSION_HEADING.match, reversed(lines[:number]))
                        if match), None)
        if version in released:
            problems.append(f"{CHANGELOG}:{number}: {text!r} is under [{version}], released before this "
                            f"change; it belongs in a fragment {FRAGMENTS}/<name>.md")
        elif version == "Unreleased" and not VERSION_HEADING.match(text) and already.get(text, 0) < 0:
            already[text] += 1
            problems.append(f"{CHANGELOG}:{number}: {text!r} is added under ## [Unreleased]; put it in a "
                            f"fragment {FRAGMENTS}/<name>.md instead ({FRAGMENTS}/{FRAGMENTS_README})")
    return problems
# Each pull request records its entry as its own file here, so two open at once never edit the same
# lines; the release joins them into CHANGELOG.md's Unreleased section (RELEASING.md, step 7).
FRAGMENTS = "changelog.d"
FRAGMENTS_README = "README.md"
# Keep a Changelog's sections, in its order. Known limitations is the release entry's own, written at
# release time above these.
FRAGMENT_SECTIONS = ("Added", "Changed", "Deprecated", "Removed", "Fixed", "Security")


def fragment_changes(base, head, cwd=None):
    """Each fragment `head` adds or edits since the merge base, as (path, text at `head`), the text
    None when it is not UTF-8; None when git cannot say. A deleted fragment is not listed: the
    release commit deletes them all."""
    try:
        merge_base = _git(["merge-base", base, head], cwd).strip()
        listed = _git(["diff", "--name-only", "--no-renames", "--diff-filter=d", "-z",
                       f"{merge_base}..{head}", "--", f":(top){FRAGMENTS}"], cwd)
        changes = []
        for path in filter(None, listed.split("\0")):
            try:
                changes.append((path, _git(["show", f"{head}:{path}"], cwd)))
            except UnicodeDecodeError:
                changes.append((path, None))
    except (OSError, subprocess.CalledProcessError, UnicodeDecodeError):
        return None
    return changes


def fragment_problems(path, text):
    """What keeps a fragment from joining into the changelog as written: a file outside the
    directory's own level or not Markdown, which the join would never read, or a line that is neither
    a known `### ` heading, a `- ` entry under one, nor an indented continuation of that entry."""
    folder, _, name = path.rpartition("/")
    if folder != FRAGMENTS or not name.endswith(".md") or name == ".md":
        return [f"{path}: a changelog fragment is a file {FRAGMENTS}/<name>.md, directly in {FRAGMENTS}/"]
    if name == FRAGMENTS_README:
        return []
    if text is None:
        return [f"{path}: not UTF-8"]
    if "\r" in text:
        return [f"{path}: holds a carriage return; write it with Unix line endings"]
    problems = []
    section, entries, item = None, {}, False
    for number, line in enumerate(text.split("\n"), 1):
        if not line.strip():
            continue
        if line.startswith("### "):
            section = line[4:].strip()
            item = False
            if section not in FRAGMENT_SECTIONS:
                problems.append(f"{path}:{number}: {line!r} is not one of the sections "
                                f"{', '.join(FRAGMENT_SECTIONS)}")
                section = None
                continue
            entries.setdefault(section, 0)
        elif line.startswith("- ") and line[2:].strip():
            if section is None:
                problems.append(f"{path}:{number}: {line!r} is under no ### section heading")
                continue
            entries[section] += 1
            item = True
        elif line.startswith("  ") and item:
            continue
        else:
            problems.append(f"{path}:{number}: {line!r} is neither a ### section heading, a '- ' entry "
                            f"nor an indented continuation of one")
    problems += [f"{path}: ### {heading} holds no entry" for heading, count in entries.items() if not count]
    if not entries and not problems:
        problems.append(f"{path}: holds no entry")
    return problems


def fragment_entries(text):
    """A valid fragment's entries by section, each entry its lines without trailing blank ones."""
    sections = {}
    current = None
    for line in text.split("\n"):
        if line.startswith("### "):
            current = sections.setdefault(line[4:].strip(), [])
        elif line.startswith("- "):
            current.append([line])
        elif current:
            current[-1].append(line)
    for entries in sections.values():
        for entry in entries:
            while entry and not entry[-1].strip():
                entry.pop()
    return sections


def join_fragments(changelog, fragments):
    """`changelog` with each fragment's entries appended under its section of `## [Unreleased]`, as
    if each pull request had added its lines there by hand. A missing section is created in Keep a
    Changelog's order, after any heading not among them. `fragments` are texts in the order to join;
    none leaves the text as it is. Raises ValueError when there is no Unreleased section."""
    joined = {}
    for text in fragments:
        for section, entries in fragment_entries(text).items():
            joined.setdefault(section, []).extend(entries)
    if not joined:
        return changelog
    lines = changelog.split("\n")
    start = next((n for n, line in enumerate(lines) if line.startswith("## [Unreleased]")), None)
    if start is None:
        raise ValueError(f"{CHANGELOG} has no ## [Unreleased] section to join into")
    end = next((n for n in range(start + 1, len(lines))
                if lines[n].startswith("## ") or LINK_REFERENCE.match(lines[n])), len(lines))
    body = lines[start + 1:end]
    # The lines before the first ### heading, then each heading with the lines under it.
    cut = [n for n, line in enumerate(body) if line.startswith("### ")]
    preamble = body[:cut[0]] if cut else body
    blocks = [[body[n][4:].strip(), body[n], body[n + 1:after]]
              for n, after in zip(cut, cut[1:] + [len(body)])]

    def ended(content):
        while content and not content[-1].strip():
            content.pop()
        return content

    for section in FRAGMENT_SECTIONS:
        if section not in joined:
            continue
        added = [line for entry in joined[section] for line in entry]
        block = next((block for block in blocks if block[0] == section), None)
        if block:
            block[2] = ended(block[2]) + added + [""]
            continue
        order = FRAGMENT_SECTIONS.index(section)
        at = next((n for n, block in enumerate(blocks)
                   if block[0] in FRAGMENT_SECTIONS and FRAGMENT_SECTIONS.index(block[0]) > order), len(blocks))
        blocks.insert(at, [section, f"### {section}", [""] + added + [""]])
    if not preamble or preamble[-1].strip():
        preamble = preamble + [""]
    for block in blocks[:-1]:
        if not block[2] or block[2][-1].strip():
            block[2] = block[2] + [""]
    if end < len(lines) and blocks and (not blocks[-1][2] or blocks[-1][2][-1].strip()):
        blocks[-1][2] = blocks[-1][2] + [""]
    rebuilt = preamble + [line for block in blocks for line in [block[1], *block[2]]]
    return "\n".join(lines[:start + 1] + rebuilt + lines[end:])


def fragment_paths(top):
    """The fragments under `top`, in the order they join: by file name."""
    folder = os.path.join(top, FRAGMENTS)
    if not os.path.isdir(folder):
        return []
    return sorted(os.path.join(folder, name) for name in os.listdir(folder)
                  if name.endswith(".md") and name != FRAGMENTS_README
                  and os.path.isfile(os.path.join(folder, name)))


def changelog_join(top):
    """Joins every fragment under `top` into its CHANGELOG.md and deletes them; prints what it joined.
    Changes nothing when any fragment is invalid."""
    paths = fragment_paths(top)
    texts, problems = [], []
    for path in paths:
        relative = f"{FRAGMENTS}/{os.path.basename(path)}"
        try:
            with open(path, encoding="utf-8", newline="") as handle:
                text = handle.read()
        except UnicodeDecodeError:
            text = None
        problems += fragment_problems(relative, text)
        texts.append(text)
    if problems:
        print("\n".join(problems), file=sys.stderr)
        return 1
    if not paths:
        print(f"no fragment in {FRAGMENTS}/; {CHANGELOG} left as it is")
        return 0
    changelog_path = os.path.join(top, CHANGELOG)
    with open(changelog_path, encoding="utf-8", newline="") as handle:
        changelog = handle.read()
    try:
        joined = join_fragments(changelog, texts)
    except ValueError as error:
        print(error, file=sys.stderr)
        return 1
    with open(changelog_path, "w", encoding="utf-8", newline="") as handle:
        handle.write(joined)
    for path in paths:
        os.remove(path)
    print(f"joined {len(paths)} fragment(s) into {CHANGELOG}'s Unreleased section and deleted them: "
          + ", ".join(os.path.basename(path) for path in paths))
    return 0


# How far back a pull request's paths are compared with main's history.
REVERT_DEPTH = 50


def reverted_main_changes(base, head, cwd=None, depth=REVERT_DEPTH, reworded=None):
    """Each path `head` changes since its merge base with `base` whose content at `head` (or absence)
    is what main held just before one of its last `depth` first-parent commits, one that changed it,
    as (path, that commit); None when git cannot say.

    Such a change sets main back: a branch squashed with `git reset --soft` onto a main that moved
    since the branch began keeps the older files in its index and commits them over the newer ones,
    and the diff shows no conflict. A path the branch edited too is not caught: telling the lines it
    dropped from a later rewrite of them flagged ordinary changes.

    A deletion that only undoes the commit that added the file is a deletion like any other, and
    counts only when the change sets back another path of that commit too. A changelog fragment the
    change deletes passes when its entries are in the changelog at `head`, however their lines are
    wrapped (a release joining them), and counts alone when the change edits the changelog without them.
    A release (its changelog has a version heading the merge base's lacks) may have put an entry in
    other words. Nothing here tells that from an entry left out, so each is added to the list
    `reworded`, as (path, entry), for a person to look for. It counts after all when the change also
    sets back another path of the commit that added the fragment: then that commit was dropped."""
    absent = re.compile(r"^0+$")

    def flat(text):
        return " ".join(text.split())

    def versions(text):
        return set(re.findall(r"^## \[\d[^\]]*\]", text, re.M))

    def blob(rev, path):
        found = subprocess.run(["git", "rev-parse", "-q", "--verify", f"{rev}:{path}"], capture_output=True,
                               cwd=cwd)
        return found.stdout.decode("utf-8").strip() if found.returncode == 0 else None

    try:
        merge_base = _git(["merge-base", base, head], cwd).strip()
        paths = list(filter(None, _git(["diff", "--name-only", "--no-renames", "-z",
                                        f"{merge_base}..{head}"], cwd).split("\0")))
        # Main's last `depth` first-parent commits, whatever they changed: a path's own last changes
        # would reach back to the commit that added it, however old.
        oldest = _git(["rev-list", "--first-parent", f"--skip={depth}", "-n1", merge_base], cwd).strip()
        window = f"{oldest}..{merge_base}" if oldest else merge_base
        changelog = _git(["show", f"{head}:{CHANGELOG}"], cwd) \
            if CHANGELOG in paths and blob(head, CHANGELOG) else None
        before = _git(["show", f"{merge_base}:{CHANGELOG}"], cwd) if blob(merge_base, CHANGELOG) else ""
        released = changelog is not None and bool(versions(changelog) - versions(before))
        found, creations, absent_entries = [], [], {}
        for path in paths:
            at_head = blob(head, path)
            # A release that deletes a fragment whose entries it did not join loses them.
            unjoined = False
            if at_head is None and changelog is not None and path.startswith(f"{FRAGMENTS}/") \
                    and os.path.basename(path) != FRAGMENTS_README:
                text = _git(["show", f"{merge_base}:{path}"], cwd)
                entries = [text] if fragment_problems(path, text) else \
                    ["\n".join(entry) for section in fragment_entries(text).values() for entry in section]
                missing = [flat(entry) for entry in entries if flat(entry) not in flat(changelog)]
                if not missing:
                    continue
                if released and reworded is not None:
                    absent_entries[path] = missing
                unjoined = not absent_entries.get(path)
            # Per commit: a NUL, its hash, then the path's raw diff line, whose third field is the
            # path's blob before the commit (all zeros: absent).
            log = _git(["log", "--first-parent", "--diff-merges=first-parent", "--no-renames", "--no-abbrev",
                        "--raw", "--format=%x00%H", window, "--", f":(top,literal){path}"], cwd)
            for entry in filter(None, log.split("\0")):
                commit, _, raw = entry.strip().partition("\n")
                fields = raw.split()
                if len(fields) < 4:
                    continue
                before = None if absent.match(fields[2]) else fields[2]
                if before == at_head:
                    (creations if before is None and not unjoined else found).append((path, commit))
                    break
    except (OSError, subprocess.CalledProcessError, UnicodeDecodeError):
        return None
    dropped = {commit for _, commit in found} \
        | {commit for path, commit in creations if path not in absent_entries
           and any(other in absent_entries and by == commit for other, by in creations)}
    found += [(path, commit) for path, commit in creations if commit in dropped]
    for path, missing in absent_entries.items():
        if path not in {path for path, _ in found}:
            reworded += [(path, entry) for entry in missing]
    return sorted(found)


# A download that failed in transit: a dropped connection or a TLS handshake the server ended (which
# no Gradle setting retries), a timeout, or a 408, 429 or 5xx that outlasted Gradle's own retries.
# Gradle's wording: when it moves, nothing matches and the build fails as it did before.
DOWNLOAD_FAILED = ("Could not GET '", "Could not HEAD '", "Could not download")
# A resolution that would fail the same way again.
NOT_TRANSIENT = re.compile(r"status code (?:401|403|404)\b|Could not find ")
FAILURE_BLOCK = re.compile(r"^\* What went wrong:\n(.*?)(?=^\* What went wrong:|^\* Try:|\Z)", re.M | re.S)


def download_failure(output):
    """The line naming the download a failed build could not make, or None when the build failed for
    any other reason too. Only the build's own failure blocks are read: a test whose build failed to
    resolve reports as failing tests, not as a download."""
    blocks = FAILURE_BLOCK.findall(output)
    found = None
    for block in blocks:
        lines = [line.strip().lstrip("> ") for line in block.splitlines()
                 if any(marker in line for marker in DOWNLOAD_FAILED)]
        if not lines or NOT_TRANSIENT.search(block):
            return None
        found = found or lines[-1]
    return found


def runnable(command, windows=None):
    """`command`, with a leading `./gradlew` as the batch file on Windows: CreateProcess cannot
    start the shell script."""
    if windows is None:
        windows = os.name == "nt"
    if windows and command[:1] == ["./gradlew"]:
        return [os.path.abspath("gradlew.bat")] + command[1:]
    return command


def run_teed(command):
    """Runs `command`, passing its output through as it comes; (exit code, output).

    The bytes pass through as written: decoded and re-encoded, a character a Windows console cannot
    encode raised there, losing the rest of the log and the build's exit code."""
    process = subprocess.Popen(runnable(command), stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    console = getattr(sys.stdout, "buffer", None)
    output = []
    for line in process.stdout:
        if console is None:
            sys.stdout.write(line.decode("utf-8", errors="replace"))
        else:
            sys.stdout.flush()
            console.write(line)
            console.flush()
        output.append(line)
    return process.wait(), b"".join(output).decode("utf-8", errors="replace")


# Seconds before the rerun after a rate limit, whatever `--pause` says: a rerun a minute after a 429
# hit it again, as a repository counts an address's requests over time.
RATE_LIMIT_PAUSE = 300
# A 429 in Gradle's words (`status code 429`) and in Maven's resolver's (`status code: 429`).
RATE_LIMITED = re.compile(r"status code:? 429\b")


# Gradle's words for a file whose bytes `gradle/verification-metadata.xml` does not hold.
CHECKSUM_REFUSED = "Dependency verification failed"


def explain_checksum(output):
    """Prints what to do when a build refused a file for its checksum; whether it did."""
    if CHECKSUM_REFUSED not in output:
        return False
    print("::error title=a dependency has no matching checksum::Did this change move a dependency's or a plugin's "
          "version? Run `python3 .github/pin_dependencies.py` and commit gradle/verification-metadata.xml. If it did "
          "not, a repository served other bytes than the pinned ones: pin nothing, find out why.", flush=True)
    return True


def rerun_on_download_failure(command, pause=60, sleep=time.sleep):
    """Runs `command`, and once more after `pause` seconds (`RATE_LIMIT_PAUSE` after a 429) when it
    failed on a dependency download alone; the exit code of the last run. The second run reuses
    what the first built."""
    code, output = run_teed(command)
    if code != 0 and explain_checksum(output):
        return code
    why = download_failure(output) if code != 0 else None
    if why is None:
        return code
    if RATE_LIMITED.search(why):
        pause = RATE_LIMIT_PAUSE
    print(f"rerunning in {pause}s, once: the build failed on a dependency download: {why}", flush=True)
    sleep(pause)
    return run_teed(command)[0]


# A download the server refused for now: a rate limit or an error of its own.
REFUSED_FOR_NOW = re.compile(r"status code:? (?:429|5\d\d)\b")
# Seconds before each further try. A rate limit counts an address's requests over minutes, which
# Gradle's own retries, 30 seconds in all, do not outlast. Reached only when Central's mirror failed
# or did not answer, and Central or the Plugin Portal refuses too.
REFUSED_WAITS = (60, 120, 240)


# What Gradle prints in place of a cause it named already.
SAME_CAUSE = re.compile(r"due to earlier error|more failures? with (?:an )?identical cause")


def innermost_causes(block):
    """The causes in a failure block that name no further one: Gradle indents each below what it caused."""
    causes = [(len(line) - len(line.lstrip()), line.strip().lstrip("> "))
              for line in block.splitlines() if line.lstrip().startswith("> ")]
    if not causes:
        return [" ".join(block.split())]
    return [text for (depth, text), below in zip(causes, causes[1:] + [(-1, "")]) if below[0] <= depth]


def refused_for_now(output):
    """The cause naming the download a repository refused for now, or None when the build failed for
    any other reason too, a dropped connection included."""
    causes = [cause for block in FAILURE_BLOCK.findall(output) for cause in innermost_causes(block)]
    refused = [cause for cause in causes if REFUSED_FOR_NOW.search(cause)]
    if not refused or any(cause not in refused and not SAME_CAUSE.search(cause) for cause in causes) \
            or not download_failure(output):
        return None
    return refused[0]


DOWNLOAD_INIT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "download-dependencies.init.gradle")
# The modules whose dependencies each set covers; the build's own plugins come with every one.
SHARED_MODULES = ("agent", "core", "mcp")
DOWNLOAD_SETS = {"all": SHARED_MODULES + ("maven", "pitest", "plugin"), "maven": SHARED_MODULES + ("maven", "pitest"),
                 "plugin": SHARED_MODULES + ("plugin",)}


def drop_central_mirror(gradle_home):
    """Leaves the Gradle builds of this machine to ask Central again; whether they asked the mirror.
    The script stays, empty: the functional tests' fixture builds are told its path."""
    installed = os.path.join(gradle_home, "init.d", CENTRAL_MIRROR_INSTALLED)
    if not os.path.isfile(installed) or os.path.getsize(installed) == 0:
        return False
    open(installed, "w", encoding="utf-8").close()
    return True


def download_dependencies(modules, spread=0, run=run_teed, sleep=time.sleep, delay=random.uniform, gradle_home=None):
    """Downloads what a build of `modules` needs into the Gradle home, trying again after each of
    `REFUSED_WAITS` while a repository refuses for now; the exit code of the last try. Each try keeps
    what the ones before it downloaded.

    Gradle asks the next repository only when one says it has no such file, never when one fails. So
    when a failure names Central's mirror, the mirror goes, for this job's later builds too, and
    Central is asked at once. A file with the wrong checksum is asked for nowhere else.

    Jobs that start together pass `spread`: each first waits a random part of those seconds."""
    gradle_home = gradle_home or default_gradle_home()
    if spread:
        pause = delay(0, spread)
        print(f"starting in {pause:.0f}s, so that jobs started together do not ask together", flush=True)
        sleep(pause)
    # No daemon: the job that publishes to Central keeps none alive beside its token.
    command = ["./gradlew", "-I", DOWNLOAD_INIT, *(f":{module}:downloadDependencies" for module in modules),
               "--no-daemon", "--console=plain"]
    code, output = run(command)
    blamed = CHECKSUM_REFUSED not in output and urllib.parse.urlsplit(CENTRAL_MIRROR).hostname in output
    if code != 0 and blamed and drop_central_mirror(gradle_home):
        print("the download failed with Central's mirror: asking Central, now and in this job's later builds", flush=True)
        code, output = run(command)
    for wait in (*REFUSED_WAITS, None):
        if code == 0 or explain_checksum(output):
            return code
        why = refused_for_now(output)
        if why is None:
            return code
        if wait is not None:
            print(f"trying again in {wait // 60} min, refused for now: {why}", flush=True)
            sleep(wait)
            code, output = run(command)
    rerun = f"gh run rerun {os.environ.get('GITHUB_RUN_ID', '<run id>')} --failed"
    print(f"still refused after {len(REFUSED_WAITS) + 1} tries over {sum(REFUSED_WAITS) // 60} minutes. No test ran, so "
          f"this is no result: wait a while, then `{rerun}`", flush=True)
    return code


# Where each functional-test task keeps its TestKit homes, the Tooling API's included, and where a
# home keeps what it downloaded: the plugin's functional tests name the homes, Gradle the cache layout.
TEST_KIT_HOME = ".gradle-test-kit-"
TEST_KIT_HOMES = (TEST_KIT_HOME, ".gradle-tooling-api-")
DOWNLOADED = os.path.join("caches", "modules-2", "files-2.1")


def home_listing(root):
    """Every file the Gradle user home `root` downloaded, as `test_kit_listing` lists it."""
    lines = []
    unreadable = lambda error: lines.append(f"  {os.path.relpath(error.filename, root)}\tERROR {error}")
    for files_dir, _, names in sorted(os.walk(os.path.join(root, DOWNLOADED), onerror=unreadable)):
        for name in sorted(names):
            path = os.path.join(files_dir, name)
            try:
                found = os.stat(path)
            except OSError as error:
                lines.append(f"  {os.path.relpath(path, root)}\tERROR {error}")
                continue
            modified = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(found.st_mtime))
            lines.append(f"  {os.path.relpath(path, root)}\t{found.st_size}\t{modified}")
    return lines


def test_kit_listing(build_tmp):
    """Every file each TestKit home under `build_tmp` downloaded, with its size and modification
    time, one per line; an entry that cannot be read is listed with the error instead.

    A dependency a build reported missing is either absent here, never downloaded, or present,
    downloaded and then unreadable to that build: the two need different fixes.
    """
    lines = []
    for dirpath, dirnames, _ in os.walk(build_tmp):
        for home in sorted(name for name in dirnames if name.startswith(TEST_KIT_HOMES)):
            root = os.path.join(dirpath, home)
            lines.append(root)
            lines += home_listing(root)
    return lines


# What a Maven seed repository never takes: the plugin under test, which each build publishes afresh
# (and a guard mutates), the fixtures' own artifacts a test installs (all under `dev`), and the
# resolver's records of a failed download or files a stopped download left half written. A seeded
# fixture would reach later runs' builds.
SEED_EXCLUDED_DIRS = (os.path.join("io", "github", "zeuspizza"), "dev")
SEED_EXCLUDED_NAMES = ("resolver-status.properties",)


def seed_maven_repo(source, seed):
    """Copies into `seed` each file of the Maven local repository `source` it lacks; the number copied.

    A later build reads `seed` behind its own local repository and downloads none of them again."""
    added = 0
    for dirpath, dirnames, names in os.walk(source):
        relative = os.path.relpath(dirpath, source)
        if any(relative == excluded or relative.startswith(excluded + os.sep) for excluded in SEED_EXCLUDED_DIRS):
            dirnames[:] = []
            continue
        # The resolver's own bookkeeping, such as Maven 4's `.locks`, is no artifact.
        dirnames[:] = [name for name in dirnames if not name.startswith(".")]
        for name in names:
            if name.endswith((".lastUpdated", ".tmp", ".part")) or name in SEED_EXCLUDED_NAMES:
                continue
            target = os.path.join(seed, relative, name)
            if os.path.exists(target):
                continue
            os.makedirs(os.path.dirname(target), exist_ok=True)
            shutil.copy2(os.path.join(dirpath, name), target)
            added += 1
    return added


# A listing's line for one downloaded file: `files-2.1/<group>/<module>/<version>/<sha1>/<file>`.
LISTED_FILE = re.compile(r"^\s+caches[/\\]modules-2[/\\]files-2\.1[/\\]([^/\\]+)[/\\]([^/\\]+)[/\\]([^/\\]+)"
                         r"[/\\][0-9a-f]+[/\\]([^/\\\t]+)\t\d+\t")
# What a fixture build publishes itself, from this build's file repository: the plugin under test
# and the fixtures' own artifacts. A seeded copy would reach later builds in its place.
SEED_EXCLUDED_GROUPS = ("io.github.zeuspizza", "dev")
# Gradle's metadata, which resolving the module brings with it.
METADATA_EXTENSIONS = (".pom", ".module")


def seed_coordinates(listings):
    """Each `group:module:version` the TestKit home listings name, with the notation of each listed
    artifact file, `group:module:version[:classifier]@ext`, for one the plain module may not bring."""
    found = {}
    for listing in listings:
        with open(listing, encoding="utf-8", errors="replace") as handle:
            for line in handle:
                match = LISTED_FILE.match(line)
                if not match:
                    continue
                group, module, version, name = match.groups()
                if any(group == excluded or group.startswith(excluded + ".") for excluded in SEED_EXCLUDED_GROUPS):
                    continue
                files = found.setdefault(f"{group}:{module}:{version}", {})
                stem = f"{module}-{version}"
                if name.endswith(METADATA_EXTENSIONS) or not name.startswith(stem) or name[len(stem):][:1] not in "-.":
                    continue
                rest = name[len(stem):]
                if rest.startswith("."):
                    files[name] = f"{group}:{module}:{version}@{rest[1:]}"
                elif "." in rest:
                    classifier, extension = rest[1:].rsplit(".", 1)
                    files[name] = f"{group}:{module}:{version}:{classifier}@{extension}"
    return found


# Each coordinate as its own detached, non-transitive configuration with a Java runtime
# classpath's attributes: Gradle picks the variant from the module's metadata as a fixture does
# and files it under the same index entries. A platform (a BOM) resolves as one. A coordinate that
# does not resolve is printed and the rest go on. Google's repository (the Android Gradle plugin),
# Central, then the plugin portal, in the fixtures' order: Gradle files what it found, or did not,
# per repository. Last, the one repository a single fixture declares, for the two groups it takes.
SEED_BUILD = """
plugins {
    id 'java'
}
repositories {
    google()
    mavenCentral()
    gradlePluginPortal()
    maven {
        url = 'https://repo.gradle.org/gradle/libs-releases'
        content { includeGroup('net.rubygrapefruit'); includeGroup('org.gradle.fileevents') }
    }
}
def resolve(String notation, boolean platform) {
    def runtime = configurations.runtimeClasspath.attributes
    def dependency = dependencies.create(notation)
    def configuration = configurations.detachedConfiguration(platform ? dependencies.platform(dependency) : dependency)
    configuration.transitive = false
    runtime.keySet().each { configuration.attributes.attribute(it, runtime.getAttribute(it)) }
    def artifacts = configuration.incoming.artifactView { lenient = true }.artifacts
    [artifacts.artifacts.collect { it.file.name } as Set, artifacts.failures]
}
def seed(String notation) {
    def (brought, failures) = resolve(notation, false)
    if (failures && !notation.contains('@') && resolve(notation, true)[1].isEmpty()) {
        return brought
    }
    failures.each { println "not seeded: ${notation}: ${it.message?.readLines()?.find()}" }
    brought
}
file('coordinates.tsv').eachLine { line ->
    def fields = line.split('\\t') as List
    def brought = seed(fields[0])
    fields.drop(1).collate(2).each { name, notation ->
        if (!brought.contains(name)) {
            seed(notation)
        }
    }
}
"""


def gradle_seed(home, listings, version, run=subprocess.call):
    """Resolves into the Gradle user home `home`, under Gradle `version`, every module the listings
    name; the build's exit code. The distribution is kept beside the build, not in `home`.

    What `home` already holds is resolved again, from its cache: a repository added to the seed
    build since is then recorded as lacking it, and no fixture build asks that repository for it."""
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    with tempfile.TemporaryDirectory() as build:
        held = os.path.join(build, "held.txt")
        with open(held, "w", encoding="utf-8") as handle:
            handle.write("".join(line + "\n" for line in home_listing(home)))
        coordinates = seed_coordinates([*listings, held])
        os.makedirs(os.path.join(build, "gradle", "wrapper"))
        shutil.copy2(os.path.join(root, "gradlew"), os.path.join(build, "gradlew"))
        shutil.copy2(os.path.join(root, "gradle", "wrapper", "gradle-wrapper.jar"),
                     os.path.join(build, "gradle", "wrapper", "gradle-wrapper.jar"))
        with open(os.path.join(build, "gradle", "wrapper", "gradle-wrapper.properties"), "w", encoding="utf-8") as handle:
            handle.write("distributionBase=PROJECT\ndistributionPath=wrapper/dists\n"
                         f"distributionUrl=https\\://services.gradle.org/distributions/gradle-{version}-bin.zip\n"
                         "zipStoreBase=PROJECT\nzipStorePath=wrapper/dists\n")
        with open(os.path.join(build, "settings.gradle"), "w", encoding="utf-8") as handle:
            handle.write("rootProject.name = 'gradle-seed'\n")
        with open(os.path.join(build, "build.gradle"), "w", encoding="utf-8") as handle:
            handle.write(SEED_BUILD)
        with open(os.path.join(build, "coordinates.tsv"), "w", encoding="utf-8") as handle:
            for coordinate, files in sorted(coordinates.items()):
                handle.write("\t".join([coordinate] + [part for item in sorted(files.items()) for part in item]) + "\n")
        print(f"resolving {len(coordinates)} modules into {home} on Gradle {version}", file=sys.stderr, flush=True)
        environment = {key: value for key, value in os.environ.items() if key != "GRADLE_RO_DEP_CACHE"}
        environment["GRADLE_USER_HOME"] = home
        # Through the mirror as the fixture builds go: Gradle files metadata per repository.
        init = os.environ.get(CENTRAL_MIRROR_INIT_ENV, "")
        mirrored = ["-I", init] if init and os.path.isfile(init) else []
        return run([os.path.join(build, "gradlew"), "--no-daemon", "--console=plain", "-q", *mirrored, "--dry-run", "help"],
                   cwd=build, env=environment)


def gradle_seed_size(home):
    """The number of files and their bytes in the Gradle user home `home`'s `caches/modules-2`."""
    files = size = 0
    for dirpath, _, names in os.walk(os.path.join(home, "caches", "modules-2")):
        for name in names:
            files += 1
            size += os.path.getsize(os.path.join(dirpath, name))
    return files, size


# Google's mirror of Maven Central, which every CI job asks instead of Central: Central answers a
# runner pool's shared address with 429 under load, and one such answer failed whole jobs. The init
# script names the same URL.
CENTRAL_MIRROR = "https://maven-central.storage-download.googleapis.com/maven2/"
# What the probe asks for: a file Central will always hold.
CENTRAL_MIRROR_PROBE = "org/apache/maven/apache-maven/3.9.0/apache-maven-3.9.0.pom"
CENTRAL_MIRROR_INIT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "central-mirror.init.gradle")
CENTRAL_MIRROR_INSTALLED = "yoriwake-central-mirror.gradle"
# The functional harnesses read these: the URL for the Maven fixtures' settings,
# the installed init script for each TestKit home and the Gradle seed.
CENTRAL_MIRROR_ENV = "YORIWAKE_CENTRAL_MIRROR"
CENTRAL_MIRROR_INIT_ENV = "YORIWAKE_CENTRAL_MIRROR_INIT"
# mvnw downloads its Maven distribution from this base (the wrapper appends /org/apache/maven/...),
# else from Central, which the mirror does not cover.
MVNW_REPOURL_ENV = "MVNW_REPOURL"

# Maven guests: a mirror of the `central` id, the super POM's and the one a build redeclares Central
# under, since Maven merges every repository's metadata for a version range or a plugin prefix and a
# Central left behind the mirror would still be asked; and an active profile that lists the mirror
# before the build's other repositories. A Central URL under another id is not covered.
CENTRAL_MIRROR_SETTINGS = f"""  <mirrors>
    <mirror>
      <id>yoriwake-central-mirror-of-central</id>
      <mirrorOf>central</mirrorOf>
      <url>{CENTRAL_MIRROR}</url>
    </mirror>
  </mirrors>
  <profiles>
    <profile>
      <id>yoriwake-central-mirror</id>
      <repositories>
        <repository>
          <id>yoriwake-central-mirror</id>
          <url>{CENTRAL_MIRROR}</url>
          <snapshots><enabled>false</enabled></snapshots>
        </repository>
      </repositories>
      <pluginRepositories>
        <pluginRepository>
          <id>yoriwake-central-mirror</id>
          <url>{CENTRAL_MIRROR}</url>
          <snapshots><enabled>false</enabled></snapshots>
        </pluginRepository>
      </pluginRepositories>
    </profile>
  </profiles>
  <activeProfiles><activeProfile>yoriwake-central-mirror</activeProfile></activeProfiles>
"""


def default_gradle_home():
    return os.environ.get("GRADLE_USER_HOME") or os.path.join(os.path.expanduser("~"), ".gradle")


def mirror_reachable(timeout=20):
    """Whether the mirror serves the probe's file now."""
    request = urllib.request.Request(CENTRAL_MIRROR + CENTRAL_MIRROR_PROBE, method="HEAD")
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return response.status == 200
    except (OSError, http.client.HTTPException):
        return False


def install_central_mirror(gradle_home, maven_home, reachable=mirror_reachable):
    """Points this machine's Gradle and Maven builds at the mirror; the environment lines the
    job's later steps need, or none when the mirror did not answer and nothing was installed.

    The mirror and the profile join a Maven `settings.xml` already there, as setup-java writes one;
    a file with mirrors or profiles of its own is left alone."""
    if not reachable():
        print(f"the Central mirror {CENTRAL_MIRROR} did not answer: builds resolve from Central", file=sys.stderr)
        return []
    init_dir = os.path.join(gradle_home, "init.d")
    os.makedirs(init_dir, exist_ok=True)
    installed = os.path.join(init_dir, CENTRAL_MIRROR_INSTALLED)
    shutil.copyfile(CENTRAL_MIRROR_INIT, installed)
    settings = os.path.join(maven_home, "settings.xml")
    try:
        with open(settings, encoding="utf-8") as handle:
            existing = handle.read()
    except FileNotFoundError:
        existing = "<settings>\n</settings>\n"
    if "yoriwake-central-mirror" in existing:
        pass
    elif any(own in existing for own in ("<mirrors>", "<profiles>", "<activeProfiles>")) \
            or "</settings>" not in existing:
        print(f"{settings} has mirrors or profiles of its own: Maven builds resolve as it says", file=sys.stderr)
    else:
        # setup-java writes one holding only its <servers>: the mirror and the profile join it.
        at = existing.rindex("</settings>")
        os.makedirs(maven_home, exist_ok=True)
        with open(settings, "w", encoding="utf-8") as handle:
            handle.write(existing[:at] + CENTRAL_MIRROR_SETTINGS + existing[at:])
    print(f"Gradle and Maven builds ask {CENTRAL_MIRROR} instead of Central", file=sys.stderr)
    return [f"{CENTRAL_MIRROR_ENV}={CENTRAL_MIRROR}", f"{CENTRAL_MIRROR_INIT_ENV}={installed}",
            f"{MVNW_REPOURL_ENV}={CENTRAL_MIRROR.rstrip('/')}"]


# The one code-scanning result left out of the upload: the release check's matrix runs the commit a
# maintainer dispatches, and CodeQL accepts no check in front of a `workflow_dispatch` checkout (no
# control check of the Actions pack, 2.27.4, covers that event), so no change to the workflow can
# answer it. Only this rule on this file: the same rule elsewhere, or another rule here, still uploads.
CODEQL_EXCLUDED = ("actions/cache-poisoning/poisonable-step", ".github/workflows/matrix.yml")


def codeql_exclude(path):
    """Removes from the SARIF file at `path` the results of `CODEQL_EXCLUDED`'s rule on its file; the
    number removed."""
    with open(path, encoding="utf-8") as handle:
        sarif = json.load(handle)
    removed = 0
    rule, excluded = CODEQL_EXCLUDED
    for run in sarif.get("runs", []):
        kept = [result for result in run.get("results", [])
                if not (result.get("ruleId") == rule
                        and [location.get("physicalLocation", {}).get("artifactLocation", {}).get("uri")
                             for location in result.get("locations", [])] == [excluded])]
        removed += len(run.get("results", [])) - len(kept)
        run["results"] = kept
    with open(path, "w", encoding="utf-8") as handle:
        json.dump(sarif, handle)
    return removed


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)

    rerun = sub.add_parser("rerun-on-download-failure",
                           help="run a build, and once more when it failed on a dependency download")
    rerun.add_argument("--pause", type=int, default=60, help="seconds before the rerun")
    rerun.add_argument("build", nargs=argparse.REMAINDER, help="-- then the command")

    temurin = sub.add_parser("temurin-version",
                             help="print the name setup-java installs a captured Temurin JDK by")
    temurin.add_argument("installed")

    locate = sub.add_parser("find-map", help="print the newest map directory, and its record count")
    locate.add_argument("project_dir")

    mutate = sub.add_parser("mutate", help="apply the cross-OS check's mutation")
    mutate.add_argument("source")

    restore = sub.add_parser("restore", help="undo the mutation")
    restore.add_argument("source")

    discard = sub.add_parser("discard", help="remove a previous step's results")
    discard.add_argument("project_dir")
    discard.add_argument("--map", action="store_true", help="also delete the map directory")

    checks = sub.add_parser("needs-checks", help="print true unless a pull request changes only documents no check reads")
    checks.add_argument("base")
    checks.add_argument("head")

    scoped = sub.add_parser("scope", help="print unit=, maven=, gradle= and docs=: the job groups a pull request needs")
    scoped.add_argument("base")
    scoped.add_argument("head")

    narrow = sub.add_parser("narrows-guards",
                            help="print true when a pull request's guards job runs only the change's own")
    narrow.add_argument("base")
    narrow.add_argument("head")

    documents = sub.add_parser("documents-only", help="print true when a pull request changes only documents")
    documents.add_argument("base")
    documents.add_argument("head")

    reading = sub.add_parser("doc-tests", help="run every test that reads a document")
    reading.add_argument("--gradle", action="store_true", help="only those a Gradle task runs")
    reading.add_argument("arguments", nargs=argparse.REMAINDER, help="-- then arguments for the Gradle build")

    product = sub.add_parser("touches-product",
                             help="print true unless a pull request leaves the shipped sources alone")
    product.add_argument("base")
    product.add_argument("head")

    reuse = sub.add_parser("reuse-shards",
                           help="print the every-guard shards a dispatch runs, keeping an earlier run's others")
    reuse.add_argument("earlier", help="the earlier run's downloaded guard artifacts")
    reuse.add_argument("out", help="where the shards taken from it are written")
    reuse.add_argument("--run", default="")
    reuse.add_argument("--head", default="", help="the earlier run's commit")
    reuse.add_argument("--event", default="")
    reuse.add_argument("--workflow", default="", help="the earlier run's workflow file")
    reuse.add_argument("--shards", default="", help="the shards to run, as 3,6")
    reuse.add_argument("--count", type=int, required=True)

    pushed = sub.add_parser("reuse-on-push",
                            help="print unit=, maven=, gradle=, docs= and reused=: what a push to main still runs")
    pushed.add_argument("answers", help="a directory of proved.json, pulls.json, runs.json, jobs.json and changes.log")
    pushed.add_argument("--sha", required=True)
    pushed.add_argument("--tree", required=True)

    changelog = sub.add_parser("changelog",
                               help="fail when a change adds a changelog line under a released version "
                                    "or under Unreleased, or a changelog fragment that does not join")
    changelog.add_argument("base")
    changelog.add_argument("head")

    reverts = sub.add_parser("reverts",
                             help="fail when a change sets a path back to what main held before one of "
                                  "its recent commits changed it")
    reverts.add_argument("base")
    reverts.add_argument("head")

    sub.add_parser("changelog-join",
                   help="join every changelog.d fragment into CHANGELOG.md's Unreleased section and delete them")

    seeded = sub.add_parser("seed-maven-repo",
                            help="copy what a Maven local repository downloaded into a seed; print added=")
    seeded.add_argument("source")
    seeded.add_argument("seed")

    seeding = sub.add_parser("gradle-seed",
                             help="resolve into a Gradle user home every module TestKit home listings name")
    seeding.add_argument("home")
    seeding.add_argument("listings", nargs="+")
    seeding.add_argument("--gradle", required=True, help="the Gradle version that resolves them")

    sizing = sub.add_parser("gradle-seed-size", help="print files= and bytes= of a Gradle user home's modules-2")
    sizing.add_argument("home")

    sub.add_parser("central-mirror",
                   help="make this machine's Gradle and Maven builds ask Central's mirror instead of Central")

    downloading = sub.add_parser("download-dependencies",
                                 help="download what a build needs, waiting out a repository that refuses for now")
    downloading.add_argument("set", choices=sorted(DOWNLOAD_SETS))
    downloading.add_argument("--spread", type=int, default=0,
                             help="first wait a random part of these seconds, for jobs that start together")

    excluding = sub.add_parser("codeql-exclude",
                               help="drop the excluded code-scanning rule's results on its one file from a SARIF file")
    excluding.add_argument("sarif")

    homes = sub.add_parser("list-test-kit-homes",
                           help="list what each TestKit home under a build directory downloaded")
    homes.add_argument("build_tmp")

    args = parser.parse_args(argv)

    if args.command == "central-mirror":
        lines = install_central_mirror(default_gradle_home(), os.path.join(os.path.expanduser("~"), ".m2"))
        if lines and os.environ.get("GITHUB_ENV"):
            with open(os.environ["GITHUB_ENV"], "a", encoding="utf-8") as handle:
                handle.write("".join(line + "\n" for line in lines))
        return 0

    if args.command == "download-dependencies":
        return download_dependencies(DOWNLOAD_SETS[args.set], args.spread)

    if args.command == "codeql-exclude":
        print(f"removed {codeql_exclude(args.sarif)} result(s) of {CODEQL_EXCLUDED[0]} on {CODEQL_EXCLUDED[1]}")
        return 0

    if args.command == "seed-maven-repo":
        added = seed_maven_repo(args.source, args.seed) if os.path.isdir(args.source) else 0
        print(f"{added} files added to {args.seed}", file=sys.stderr)
        print(f"added={added}")
        return 0

    if args.command == "list-test-kit-homes":
        lines = test_kit_listing(args.build_tmp)
        print("\n".join(lines) if lines else f"no TestKit home under {args.build_tmp}")
        homes = sum(1 for line in lines if not line.startswith(" "))
        files = sum(1 for line in lines if line.startswith(" ") and "\tERROR " not in line)
        print(f"the TestKit homes downloaded {files} files ({homes} homes)", file=sys.stderr)
        return 0

    if args.command == "gradle-seed":
        return gradle_seed(args.home, args.listings, args.gradle)

    if args.command == "gradle-seed-size":
        files, size = gradle_seed_size(args.home)
        print(f"files={files}")
        print(f"bytes={size}")
        return 0

    if args.command == "changelog-join":
        try:
            top = _git(["rev-parse", "--show-toplevel"], None).strip()
        except (OSError, subprocess.CalledProcessError):
            print("changelog-join runs inside the repository", file=sys.stderr)
            return 1
        return changelog_join(top)

    if args.command == "changelog":
        change = changelog_change(args.base, args.head)
        if change is None:
            print(f"git could not read {CHANGELOG} between {args.base} and {args.head}", file=sys.stderr)
            return 1
        problems = changelog_problems(*change)
        fragments = fragment_changes(args.base, args.head)
        if fragments is None:
            print(f"git could not read {FRAGMENTS}/ between {args.base} and {args.head}", file=sys.stderr)
            return 1
        for path, text in fragments:
            problems += fragment_problems(path, text)
        for problem in problems:
            print(problem)
        return 1 if problems else 0
    if args.command == "reverts":
        reworded = []
        found = reverted_main_changes(args.base, args.head, reworded=reworded)
        if found is None:
            print(f"git could not compare {args.head} with main's history from {args.base}", file=sys.stderr)
            return 1
        for path, entry in reworded:
            entry = entry.replace("%", "%25")
            print(f"::warning title=changelog entry not found as written::{path}: find it in the new version's "
                  f"section in other words, or put it back: {entry}")
        for path, commit in found:
            subject = _git(["log", "-1", "--format=%h %s", commit], None).strip()
            print(f"{path}: sets main back to its state before {subject}")
        if found:
            print("A squash onto a main that moved keeps the older files: squash onto the merge base, "
                  "or label the pull request reverts-main when the revert is meant.")
        return 1 if found else 0
    if args.command == "rerun-on-download-failure":
        build = args.build[1:] if args.build[:1] == ["--"] else args.build
        if not build:
            parser.error("rerun-on-download-failure needs a command after --")
        return rerun_on_download_failure(build, pause=args.pause)

    if args.command == "reuse-shards":
        shards, why = reuse_shards(args.earlier, args.out, args.run, args.head, args.event, args.workflow,
                                   parse_shards(args.shards), args.count)
        print(json.dumps(shards))
        print(f"every shard runs: {why}" if why else
              f"shards {', '.join(map(str, shards))} run; the others are run {args.run}'s", file=sys.stderr)
        return 0

    if args.command == "reuse-on-push":
        try:
            with open(os.path.join(args.answers, "changes.log"), encoding="utf-8", errors="replace") as handle:
                log = handle.read()
        except OSError:
            log = None
        proved, pulls, runs, jobs = (_read_json(os.path.join(args.answers, f"{name}.json"))
                                     for name in ("proved", "pulls", "runs", "jobs"))
        answer, why = documents_since_proved(args.sha, proved) or reuse_on_push(args.sha, args.tree, pulls, runs, jobs, log)
        for name in REUSABLE + ("docs",):
            print(f"{name}={'true' if answer.get(name) else 'false'}")
        print(f"reused={' '.join(why.split())}")
        return 0

    if args.command == "temurin-version":
        print(temurin_version(args.installed, java_runtime_version(), temurin_releases(args.installed)))
        return 0

    if args.command == "scope":
        paths = changed_paths(args.base, args.head)
        answer = scope(paths if paths is not None else [], shard_table_modules(args.base, args.head))
        answer["docs"] = paths is not None and needs_doc_tests(paths)
        for name in REUSABLE + ("docs",):
            print(f"{name}={'true' if answer[name] else 'false'}")
        return 0

    if args.command == "narrows-guards":
        paths = changed_paths(args.base, args.head)
        catalog = paths is not None and GUARD_HARNESS in paths and catalog_only(args.base, args.head)
        print("true" if paths is not None and narrows_guards(paths, catalog) else "false")
        return 0

    if args.command == "documents-only":
        paths = changed_paths(args.base, args.head)
        print("true" if paths is not None and documents_only(paths) else "false")
        return 0

    if args.command == "doc-tests":
        return doc_tests(args.gradle, args.arguments[1:] if args.arguments[:1] == ["--"] else args.arguments)

    if args.command == "touches-product":
        paths = changed_paths(args.base, args.head)
        print("true" if paths is None or touches_product(paths) else "false")
        return 0

    if args.command == "needs-checks":
        paths = changed_paths(args.base, args.head)
        print("true" if paths is None or needs_checks(paths) else "false")
        return 0

    if args.command == "find-map":
        found = find_map(args.project_dir)
        if not found:
            print(f"no map under {args.project_dir}/.gradle/yoriwake", file=sys.stderr)
            return 1
        newest = found[0]
        # The map file, not its directory: the workflow greps what this prints, and grepping a
        # directory fails the job under `set -eu`.
        print(os.path.join(newest, MAP_FILE))
        print(f"map has {records(newest)} records", file=sys.stderr)
        return 0

    if args.command == "mutate":
        edit(args.source, *mutation_for(args.source))
        print(f"mutated {args.source}", file=sys.stderr)
        return 0

    if args.command == "restore":
        old, new = mutation_for(args.source)
        edit(args.source, new, old)
        print(f"restored {args.source}", file=sys.stderr)
        return 0

    if args.command == "discard":
        for path in discard_results(args.project_dir, drop_map=args.map):
            print(f"discarded {path}", file=sys.stderr)
        return 0

    return 2


if __name__ == "__main__":
    sys.exit(main())
