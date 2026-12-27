"""Checks a supported-matrix run, and that the reference's table and the workflow's cells agree.

A cell is an operating system, a Gradle version and a daemon JDK, labelled `<os>/<gradle>/<jdk>`. It
is one job of `matrix.yml`, or two that each run half of the functional test classes. A row of the reference's supported matrix names the cells that prove it and
the tests that do. A row is only as good as the run behind it, so a green job is not enough:

- the cell ran its label's Gradle and JDK, as `MatrixCellIdentityTest` observed them, and results
  from one functional task only;
- a cell run as two halves has both, of the same functional task, and no test ran in both;
- it ran the same tests as the reference cell, none failed, and none skipped unless
  `matrix-skips.txt` names the test, the cells and the reason;
- every row's proving tests passed in every cell the row names;
- every job ran the candidate commit.

A run is late to learn of a skip nobody listed, so `test_ci.py` reads the tests' sources on every pull
request too (`unlisted_skips`): a test that can skip has a line in `matrix-skips.txt`, or is said there
to skip in no cell.

`table` needs no run and is called from `test_ci.py` on every pull request:

    python .github/matrix_check.py table
    python .github/matrix_check.py results <artifacts-dir> --candidate <sha>
"""

import argparse
import fnmatch
import functools
import os
import re
import sys
import xml.etree.ElementTree as ElementTree

HERE = os.path.dirname(os.path.abspath(__file__))
WORKFLOW = os.path.join(HERE, "workflows", "matrix.yml")
REFERENCE = os.path.join(os.path.dirname(HERE), "docs", "reference.md")
SKIPS = os.path.join(HERE, "matrix-skips.txt")

TABLE_HEADING = "### Supported matrix"
REFERENCE_CELL = "linux/9.8.0/21"
IDENTITY_TEST = "MatrixCellIdentityTest.the builds run on the Gradle and daemon JDK this cell asks for"
EARLY_ACCESS_TEST = "TestJvmRangeFunctionalTest.test JVM on the newest early-access JDK"
# The line the early-access case prints for tests it ran beyond the ceilings' prediction: the safe
# direction, so a warning for the release to record rather than a failure.
EARLY_ACCESS_WIDER = "yoriwake-early-access-wider"

CELL_LINE = re.compile(
    r"^\s*-\s*\{\s*os:\s*(\w+),\s*runner:\s*([\w.-]+),\s*gradle:\s*'([\d.]+)',\s*task:\s*(\w+),"
    r"\s*jdk:\s*'(\d+)'(?:,\s*half:\s*([12]))?\s*\}\s*$"
)
# What a cell's runner must start with for its OS label to be true: a label is the claim a row rests
# on, and nothing the cell runs reports the operating system.
RUNNERS = {"linux": "ubuntu-", "macos": "macos-", "windows": "windows-"}

# The axes a cell is made of, with the label field each one is. A row on one of these names exactly
# the cells with its value, so the table cannot claim a version the workflow does not run.
CELL_AXES = {"OS": 0, "Gradle": 1, "Daemon JDK": 2}
OTHER_AXES = {"Test JVM JDK", "Engine", "Host"}
OS_NAMES = {"Linux": "linux", "macOS": "macos", "Windows": "windows"}


def cell_artifacts(workflow_text):
    """The artifacts each cell's results lie in, by its `<os>/<gradle>/<jdk>` label in file order:
    one, or one for each of two halves.

    A cell line this cannot read, or whose runner is not its label's OS, stops the check: a cell
    left out would be checked by nothing, and a mislabelled one would prove another OS's row. So do
    halves of different tasks: the task fixes the Gradle version, and only one half observes it.
    """
    halves, tasks = {}, {}
    for line in workflow_text.splitlines():
        if not re.match(r"^\s*-\s*\{.*\bgradle:", line):
            continue
        match = CELL_LINE.match(line)
        if not match:
            raise SystemExit(f"matrix.yml: cannot read the cell line {line.strip()!r}")
        os_name, runner, gradle, task, jdk, half = match.groups()
        if not runner.startswith(RUNNERS.get(os_name, "\0")):
            raise SystemExit(f"matrix.yml: the cell labelled {os_name} runs on {runner}")
        label = f"{os_name}/{gradle}/{jdk}"
        halves.setdefault(label, []).append(half)
        if tasks.setdefault(label, task) != task:
            raise SystemExit(f"matrix.yml: the halves of {label} run different tasks: {tasks[label]} and {task}")
    artifacts = {}
    for label, found in halves.items():
        if found not in ([None], ["1", "2"]):
            raise SystemExit(f"matrix.yml: the cell {label} is neither one line nor its halves 1 and 2: {found}")
        name = "cell-" + label.replace("/", "-")
        artifacts[label] = [name if half is None else f"{name}-{half}-of-2" for half in found]
    return artifacts


def table_rows(reference_text):
    """The supported matrix as (axis, value, cell patterns, proving tests), one per table row."""
    lines = reference_text.splitlines()
    if TABLE_HEADING not in lines:
        return []
    rows = []
    for line in lines[lines.index(TABLE_HEADING) + 1:]:
        if line.startswith("#"):
            break
        if not line.startswith("|"):
            continue
        columns = [column.strip() for column in line.strip().strip("|").split("|")]
        if columns[0] == "Axis" or set(columns[0]) <= set("-: "):
            continue
        # Still rendered as a row, so it must not drop out of the check.
        if len(columns) != 4:
            rows.append(("malformed", line.strip(), [], []))
            continue
        axis, value, named, proved = columns
        patterns = ["*/*/*" if part.strip() == "all" else part.strip().strip("`") for part in named.split(",")]
        proofs = re.findall(r"`([^`]+)`", proved)
        rows.append((axis, value, patterns, proofs))
    return rows


def matched(patterns, labels):
    return [label for label in labels if any(fnmatch.fnmatchcase(label, pattern) for pattern in patterns)]


def table_problems(labels, rows):
    """Where the table and the cell list disagree, as messages; empty when they agree."""
    problems = []
    if not labels:
        problems.append("matrix.yml lists no cells")
    if not rows:
        problems.append(f"the reference has no rows under {TABLE_HEADING!r}")
    if labels and REFERENCE_CELL not in labels:
        problems.append(f"the reference cell {REFERENCE_CELL} is not in matrix.yml")
    seen = {axis: set() for axis in CELL_AXES}
    for axis, value, patterns, proofs in rows:
        row = f"row {axis} {value!r}"
        if axis == "malformed":
            problems.append(f"{value}: a table row needs four columns: axis, value, cells, proving tests")
            continue
        if axis not in CELL_AXES and axis not in OTHER_AXES:
            problems.append(f"{row}: unknown axis")
            continue
        if not proofs:
            problems.append(f"{row}: names no proving test")
        for pattern in patterns:
            if not matched([pattern], labels):
                problems.append(f"{row}: {pattern} matches no cell in matrix.yml")
        if axis in CELL_AXES:
            field = CELL_AXES[axis]
            key = value.split()[0].rstrip(",")
            key = OS_NAMES.get(key, key)
            seen[axis].add(key)
            expected = [label for label in labels if label.split("/")[field] == key]
            if not expected:
                problems.append(f"{row}: no cell in matrix.yml runs {key}")
            elif matched(patterns, labels) != expected:
                problems.append(f"{row}: names {matched(patterns, labels)}, but the cells running {key} are {expected}")
    for axis, field in CELL_AXES.items():
        for value in sorted({label.split("/")[field] for label in labels} - seen[axis]):
            problems.append(f"matrix.yml runs {axis} {value}, which the reference's table has no row for")
    return problems


def skip_allowlist(text):
    """(test id, cell pattern, reason) per line of `matrix-skips.txt`."""
    entries = []
    for line in text.splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        parts = [part.strip() for part in line.split("|")]
        if len(parts) != 3 or not all(parts):
            raise SystemExit(f"matrix-skips.txt: expected 'test id | cells | reason', got {line!r}")
        entries.append(tuple(parts))
    return entries


def without_literals(source):
    """Kotlin source with its string and character literals and its comments blanked, at the same
    offsets: a fixture's own `assumeTrue`, written in a literal, is no skip of the test that writes it.
    The code of a literal's `${}` and the names between backticks stay. An unterminated literal raises."""
    out, i, end = list(source), 0, len(source)

    def blank(start, stop):
        for at in range(start, stop):
            if out[at] != "\n":
                out[at] = " "

    def literal(i):
        """The index after the string that starts at `i`, blanked but for its templates' code."""
        raw, start = source.startswith('"""', i), i
        i += 3 if raw else 1
        while i < end:
            if source.startswith("${", i):
                blank(start, i + 2)
                i = code(i + 2, True)
                start = i - 1
            elif raw and source.startswith('"""', i):
                while source.startswith('"', i):
                    i += 1
                blank(start, i)
                return i
            elif not raw and source[i] == '"':
                blank(start, i + 1)
                return i + 1
            else:
                i += 2 if not raw and source[i] == "\\" else 1
        raise ValueError("a string that does not end")

    def code(i, template=False):
        """Reads code from `i`, to the end or, in a template, past the brace that closes it."""
        depth = 0
        while i < end:
            start = i
            if source.startswith("//", i):
                i = source.find("\n", i)
                i = end if i < 0 else i
                blank(start, i)
            elif source.startswith("/*", i):
                nested, i = 1, i + 2
                while nested:
                    found = re.compile(r"/\*|\*/").search(source, i)
                    if not found:
                        raise ValueError("a comment that does not end")
                    nested += 1 if found.group() == "/*" else -1
                    i = found.end()
                blank(start, i)
            elif source[i] == '"':
                i = literal(i)
            elif source[i] == "'":
                i = source.index("'", i + (3 if source[i + 1] == "\\" else 2)) + 1
                blank(start, i)
            elif source[i] == "`":
                i = source.index("`", i + 1) + 1
            else:
                if source[i] == "{":
                    depth += 1
                elif source[i] == "}":
                    if template and not depth:
                        return i + 1
                    depth -= 1
                i += 1
        if template:
            raise ValueError("a template that does not end")
        return i

    code(i)
    return "".join(out)


SKIPPING = r"(?:assume[A-Z]\w*|assumingThat|abort|TestAbortedException|AssumptionViolatedException)"
SKIP_CALL = re.compile(rf"\b{SKIPPING}\s*(?:<[^(){{}}]*>\s*)?[({{]|::\s*{SKIPPING}\b")
# An import that gives one of them another name, which the calls then have.
SKIP_ALIAS = re.compile(rf"^import [\w.]+\.{SKIPPING} as \w+", re.M)
SKIP_ANNOTATION = re.compile(r"@(?:[\w.]+\.)?(?:Disabled\w*|Enabled\w+)\b")
TEST_ANNOTATION = re.compile(r"@(?:[\w.]+\.)?(?:Test|ParameterizedTest|TestFactory|RepeatedTest|TestTemplate)\b")
# A test each of whose cases takes its name from elsewhere than the function's.
NAMED_BY_CASE = re.compile(r"@(?:[\w.]+\.)?(?:ParameterizedTest|TestFactory|RepeatedTest|TestTemplate|DisplayName)\b")
LIFECYCLE = re.compile(r"@(?:[\w.]+\.)?(?:Before|After)(?:Each|All)\b")
# A name before a call's arguments, its trailing block or its type arguments, or in a reference to it.
CALLED = re.compile(r"`([^`]+)`(?=\s*[({<])|(?<![\w`])(\w+)(?=\s*[({<])|::\s*`?(\w+)")
ANNOTATION = r"@[\w.:]+(?:\((?:[^()]|\((?:[^()]|\([^()]*\))*\))*\))?"
DECLARATION = re.compile(
    rf"(?P<before>(?:(?:{ANNOTATION}|\b(?:public|private|internal|protected|open|override|abstract|final|sealed|data|inner|"
    r"inline|operator|infix|suspend|tailrec|enum|annotation|value|companion|const|lateinit)\b)\s+)*)"
    r"\b(?:(?P<class>class|object|interface)\b(?:\s+(?P<type>\w+))?|fun\b\s*(?:<[^()]*?>\s*)?(?:[\w.<>?, ]+\.)?"
    r"(?:`(?P<quoted>[^`]+)`|(?P<plain>\w+))\s*\()")


# A member that is no class and no function, which ends an expression body before it.
PROPERTY = re.compile(r"^[ \t]*(?:\w+[ \t]+)*?(?:val|var|init)\b", re.M)


@functools.lru_cache(maxsize=None)
def _parsed(source):
    """The blanked source and its declarations."""
    code = without_literals(source)
    return code, _declarations(code)


def _declarations(code):
    """Each class and function of blanked source: (declaration, its start, its end, the class around
    it by index or None). A function's expression body runs to the next member of its class."""
    depths, depth = [], 0
    for character in code:
        depth -= character == "}"
        depths.append(depth)
        depth += character == "{"
    found = [match for match in DECLARATION.finditer(code)
             # `Alpha::class` names a class and declares none; a call's `object :` is a value.
             if not code[:match.start("class")].endswith("::") or not match.group("class")]
    members = sorted([match.start() for match in found] + [match.start() for match in PROPERTY.finditer(code)])
    declared, around = [], []
    for match in found:
        depth = depths[match.start()]
        while around and declared[around[-1]][2] <= match.start():
            around.pop()
        after = match.end()
        end = next((at for at in range(after, len(code)) if depths[at] < depth), len(code))
        opened = _opening(code, after - 1 if not match.group("class") else after)
        if opened is not None:
            end = min(end, next(at for at in range(opened, len(code)) if code[at] == "}" and depths[at] == depths[opened]) + 1)
        elif match.group("class"):
            end = min(end, after)
        else:
            end = min(end, next((at for at in members if at > match.start() and depths[at] == depth), end))
        inside = around[-1] if around else None
        declared.append((match, match.start(), end, inside))
        around.append(len(declared) - 1)
    return declared


def _opening(code, at):
    """Where the body in braces of the declaration whose name or `(` is at `at` opens; None when it has
    none: an expression body, or a class without one."""
    nested = 0
    while at < len(code):
        character = code[at]
        if character in "([":
            nested += 1
        elif character in ")]":
            nested -= 1
        elif not nested and character == "{":
            return at
        elif not nested and (character in "=};" or character == "@"):
            return None
        elif not nested and character == "\n" and not re.match(r"\s*(?:[{:,]|where\b)", code[at:]) \
                and not re.search(r"[:,]\s*$", code[:at][-80:]):
            return None
        at += 1
    return None


def skipping_tests(source):
    """The tests of a Kotlin source that an assumption or a condition may skip: {(test id, whether a
    case of it names itself): the line of the skip}, `None` for the id when a skip reaches no test. One
    in a function reaches the tests that call it, through any function of the file; one run before each
    or all tests, in a property or on a class reaches every test of the class. And what another file may
    reach a skip by, as {name: line}: a function that is not private, or a class others may extend."""
    code, declared = _parsed(source)
    functions = [at for at, (match, *_) in enumerate(declared) if not match.group("class")]
    line = lambda at: code.count("\n", 0, at) + 1

    def owner(position):
        """The innermost declaration around a position, or None."""
        held = [at for at, (_, start, end, _) in enumerate(declared) if start <= position < end]
        return held[-1] if held else None

    def outermost_function(at):
        """A local function or an anonymous object belongs to the function that holds it."""
        chosen, inside = at, at
        while inside is not None:
            if inside in functions:
                chosen = inside
            inside = declared[inside][3]
        return chosen

    def class_name(at):
        names, inside = [], declared[at][3]
        while inside is not None:
            if declared[inside][0].group("class"):
                names.insert(0, declared[inside][0].group("type") or "Companion")
            inside = declared[inside][3]
        return "$".join(names)

    def tests_in(at):
        """The tests of the class at `at`, its nested classes' included."""
        _, start, end, _ = declared[at]
        return [f for f in functions if start <= declared[f][1] < end and TEST_ANNOTATION.search(declared[f][0].group("before"))]

    name = lambda f: declared[f][0].group("quoted") or declared[f][0].group("plain")
    called = {f: {a or b or c for a, b, c in CALLED.findall(code, declared[f][0].end(), declared[f][2])} for f in functions}
    reached, answer, shared = [], {}, {}
    extended = lambda at: re.search(r"\b(?:open|abstract)\b", declared[at][0].group("before")) and declared[at][0].group("type")
    for skip in SKIP_CALL.finditer(code):
        at = owner(skip.start())
        reached.append((skip.start(), outermost_function(at) if at is not None else None))
    for skip in SKIP_ANNOTATION.finditer(code):
        # An annotation stands before its declaration, inside that declaration's text.
        at = next((at for at, (match, *_) in enumerate(declared)
                   if match.start("before") <= skip.start() < match.end("before")), None)
        reached.append((skip.start(), at))
    for position, at in reached:
        tests, seen, pending = set(), set(), [at] if at is not None else []
        while pending:
            here = pending.pop()
            if here in seen:
                continue
            seen.add(here)
            match, _, _, inside = declared[here]
            if match.group("class"):
                tests.update(tests_in(here))
                if extended(here):
                    shared.setdefault(extended(here), line(position))
                continue
            if not re.search(r"\bprivate\b", match.group("before")) and here == outermost_function(here):
                shared.setdefault(name(here), line(position))
            if TEST_ANNOTATION.search(match.group("before")):
                tests.add(here)
            if LIFECYCLE.search(match.group("before")):
                while inside is not None and not declared[inside][0].group("type"):
                    inside = declared[inside][3]
                if inside is not None:
                    tests.update(tests_in(inside))
                    if extended(inside):
                        shared.setdefault(extended(inside), line(position))
            infix = re.search(r"\binfix\b", match.group("before"))
            pending += [caller for caller in functions if caller != here and (name(here) in called[caller] or (
                infix and re.search(rf"\b{re.escape(name(here))}\b", code[declared[caller][0].end():declared[caller][2]])))]
            # A property that calls it runs before each test of its class.
            for call in re.finditer(rf"(?<![\w`]){re.escape(name(here))}\s*[({{]", code):
                user = owner(call.start())
                if user is not None and declared[user][0].group("class"):
                    pending.append(user)
        for test in tests:
            by_case = bool(NAMED_BY_CASE.search(declared[test][0].group("before")))
            answer.setdefault((f"{class_name(test)}.{name(test)}", by_case), line(position))
        if not tests:
            answer.setdefault((None, False), line(position))
    return answer, shared


def declared_tests(source):
    """{test id: whether a case of it names itself} of a Kotlin source."""
    (_, declared), tests = _parsed(source), {}
    for match, _, _, inside in declared:
        if match.group("class") or not TEST_ANNOTATION.search(match.group("before")):
            continue
        names = []
        while inside is not None:
            names.insert(0, declared[inside][0].group("type") or "Companion")
            inside = declared[inside][3]
        tests[f"{'$'.join(names)}.{match.group('quoted') or match.group('plain')}"] = bool(NAMED_BY_CASE.search(match.group("before")))
    return tests


def unlisted_skips(sources, allowed, never):
    """Each skip of the functional tests nobody spoke of, and each entry whose test is gone, as
    messages. `sources` is path to text, `allowed` the test ids of `matrix-skips.txt`, `never` those of
    the tests that skip in no cell. A test whose cases name themselves needs one entry of its class that
    is no other test's name. Calls are followed within a file, so a skip another file reaches is refused.

    An entry covers its test whatever it skips for: whether it names every cell is the matrix's to say."""
    problems, tests = [], {}
    listed = re.compile(r"\bclass (?:" + "|".join(sorted({re.escape(re.split(r"[.$]", entry)[0]) for entry in (*allowed, *never)})
                                                  or ["$^"]) + r")\b")
    for path, text in sorted(sources.items()):
        # Most files hold no skip and no listed test, and are not read further.
        if listed.search(text):
            tests.update(declared_tests(text))
        for alias in SKIP_ALIAS.finditer(text):
            problems.append(f"{path}:{text.count(chr(10), 0, alias.start()) + 1}: `{alias.group()}` hides what may skip a test: "
                            "import it under its own name")
        if not SKIP_CALL.search(text) and not SKIP_ANNOTATION.search(text):
            continue
        found, shared = skipping_tests(text)
        # Every test of the file: whether an entry of the class is one of theirs is asked below.
        tests.update(declared_tests(text))
        for reached, line in sorted(shared.items()):
            used = re.compile(rf"(?<![\w`]){re.escape(reached)}(?![\w`])\s*[({{<]|`{re.escape(reached)}`\s*\(")
            problems += [f"{path}:{line}: a skip {other} reaches by `{reached}`: this check follows calls within one file, so write "
                         "it, or a private function that holds it, in each file"
                         for other, text_there in sorted(sources.items())
                         if other != path and used.search(text_there) and used.search(_parsed(text_there)[0])]
        for (test, by_case), line in sorted(found.items(), key=str):
            if test is None:
                problems.append(f"{path}:{line}: a skip no test of this file reaches: write it where the test is, so "
                                "this check can name the test")
                continue
            entries = set(allowed) | set(never)
            if test in entries or (by_case and any(
                    entry.startswith(test.split(".", 1)[0] + ".") and tests.get(entry) is None for entry in entries)):
                continue
            problems.append(f"{path}:{line}: {test} can skip: add `{test} | <cells> | <reason>` to matrix-skips.txt, or the "
                            "test to SKIPS_IN_NO_CELL in test_ci.py when no cell meets the condition")
    by_case = {test.split(".", 1)[0] for test, named in tests.items() if named}
    for where, entries in (("matrix-skips.txt", allowed), ("SKIPS_IN_NO_CELL", never)):
        problems += [f"{where} names {entry}, which no functional test is" for entry in sorted(set(entries))
                     if entry not in tests and entry.split(".", 1)[0] not in by_case]
    return problems


def test_id(classname, name):
    """`SimpleClass.test name`, without the parameter list JUnit appends."""
    return classname.rsplit(".", 1)[-1] + "." + re.sub(r"\([^()]*\)$", "", name)


def read_results(directory):
    """Every test case under a cell's results as {id: status}, and the suites' standard output."""
    statuses, output = {}, []
    for dirpath, _, filenames in os.walk(directory):
        for filename in sorted(filenames):
            if not filename.endswith(".xml"):
                continue
            suite = ElementTree.parse(os.path.join(dirpath, filename)).getroot()
            output.append(suite.findtext("system-out") or "")
            for case in suite.iter("testcase"):
                if case.find("failure") is not None or case.find("error") is not None:
                    status = "failed"
                elif case.find("skipped") is not None:
                    status = "skipped"
                else:
                    status = "passed"
                statuses[test_id(case.get("classname", ""), case.get("name", ""))] = status
    return statuses, "\n".join(output)


def proven_by(statuses, proof):
    """The cases a proving test names: one case, or every case of a class."""
    if proof in statuses:
        return {proof: statuses[proof]}
    return {case: status for case, status in statuses.items() if case.startswith(proof + ".")}


def artifact_problems(label, directory, candidate):
    """What is wrong with one artifact of a cell; its task, statuses and output, None when unreadable."""
    problems = []
    sha_file = os.path.join(directory, "sha.txt")
    if not os.path.isfile(sha_file):
        return [f"{label}: no sha.txt, so which commit it ran is unknown"], None, None, ""
    with open(sha_file, encoding="utf-8") as handle:
        sha = handle.read().strip()
    if sha != candidate:
        problems.append(f"{label}: ran {sha}, not the candidate {candidate}")
    tasks = sorted(entry for entry in os.listdir(directory) if os.path.isdir(os.path.join(directory, entry)))
    if len(tasks) != 1:
        return problems + [f"{label}: expected the results of one functional task, found {tasks}"], None, None, ""
    statuses, output = read_results(os.path.join(directory, tasks[0]))
    if not statuses:
        return problems + [f"{label}: ran no tests"], None, None, ""
    return problems, tasks[0], statuses, output


def cell_problems(label, directories, candidate, allowlist):
    """What is wrong with one cell's artifacts; the statuses they hold, or None when one is unreadable."""
    problems, statuses, output, tasks = [], {}, "", set()
    unreadable = False
    for directory in directories:
        found, task, part, printed = artifact_problems(label, directory, candidate)
        problems += found
        if part is None:
            unreadable = True
            continue
        tasks.add(task)
        twice = sorted(set(statuses) & set(part))
        if twice:
            problems.append(f"{label}: ran {len(twice)} test(s) in both halves: {twice[:5]}")
        # A failure in either half stands.
        statuses.update({case: status for case, status in part.items() if statuses.get(case) != "failed"})
        output += printed + "\n"
    if unreadable:
        return problems, None
    # Only one half holds the identity test, so the other's Gradle is known by its task alone.
    if len(tasks) > 1:
        problems.append(f"{label}: its halves ran different functional tasks: {sorted(tasks)}")
    _, gradle, jdk = label.split("/")
    if statuses.get(IDENTITY_TEST) != "passed":
        problems.append(f"{label}: the identity test did not pass ({statuses.get(IDENTITY_TEST, 'absent')})")
    observed = re.findall(r"yoriwake-cell (gradle=\S+ jdk=\S+)", output)
    if observed != [f"gradle={gradle} jdk={jdk}"]:
        problems.append(f"{label}: the builds ran on {observed or 'nothing it reported'}, not gradle={gradle} jdk={jdk}")
    for case, status in sorted(statuses.items()):
        if status == "failed":
            problems.append(f"{label}: {case} failed")
        elif status == "skipped" and not any(
            entry_id == case and fnmatch.fnmatchcase(label, cells_pattern)
            for entry_id, cells_pattern, _ in allowlist
        ):
            problems.append(f"{label}: {case} skipped, and matrix-skips.txt does not allow it here")
    return problems, statuses


def results_problems(artifacts, candidate, names, rows, allowlist):
    """Every problem with a run's artifacts, and one summary line per cell. `names` is
    `cell_artifacts`' answer: the artifacts of each cell."""
    problems, lines, ran = [], [], {}
    for entry in sorted(os.listdir(artifacts)):
        sha_file = os.path.join(artifacts, entry, "sha.txt")
        if entry.startswith("sha-"):
            if not os.path.isfile(sha_file):
                problems.append(f"{entry}: no sha.txt")
                continue
            with open(sha_file, encoding="utf-8") as handle:
                sha = handle.read().strip()
            if sha != candidate:
                problems.append(f"{entry}: ran {sha}, not the candidate {candidate}")
    for label, named in names.items():
        missing = [name for name in named if not os.path.isdir(os.path.join(artifacts, name))]
        if missing:
            problems.append(f"{label}: no artifact {', '.join(missing)}; the cell did not run or did not upload")
            continue
        found, statuses = cell_problems(label, [os.path.join(artifacts, name) for name in named], candidate, allowlist)
        problems += found
        if statuses is not None:
            ran[label] = statuses
            skipped = sum(1 for status in statuses.values() if status == "skipped")
            lines.append(f"{label}: {len(statuses)} tests, {skipped} skipped, {'ok' if not found else 'FAILED'}")
    reference = ran.get(REFERENCE_CELL)
    if reference is None:
        problems.append(f"the reference cell {REFERENCE_CELL} has no results to compare with")
    else:
        for label, statuses in ran.items():
            missing = sorted(set(reference) - set(statuses))
            extra = sorted(set(statuses) - set(reference))
            if missing:
                problems.append(f"{label}: did not run {len(missing)} test(s) the reference cell ran: {missing[:5]}")
            if extra:
                problems.append(f"{label}: ran {len(extra)} test(s) the reference cell did not: {extra[:5]}")
    for axis, value, patterns, proofs in rows:
        for label in matched(patterns, names):
            if label not in ran:
                continue
            for proof in proofs:
                cases = proven_by(ran[label], proof)
                if not cases:
                    problems.append(f"row {axis} {value!r}: {proof} did not run in {label}")
                elif any(status != "passed" for status in cases.values()):
                    problems.append(f"row {axis} {value!r}: {proof} did not pass in {label}")
    return problems, lines


def early_access_problems(directory):
    """Why the early-access job's results do not show its test passing: Gradle reports a skip as success."""
    statuses, _ = read_results(directory) if os.path.isdir(directory) else ({}, "")
    if not statuses:
        return [f"{directory}: ran no tests"]
    status = statuses.get(EARLY_ACCESS_TEST, "absent")
    return [] if status == "passed" else [f"{EARLY_ACCESS_TEST}: {status}, so the early-access JDK was not tested"]


def early_access_wider(directory):
    """The early-access case's lines naming tests it ran beyond what the ceilings predict."""
    _, output = read_results(directory) if os.path.isdir(directory) else ({}, "")
    return [line.strip() for line in output.splitlines() if line.strip().startswith(EARLY_ACCESS_WIDER + " ")]


def read(path):
    with open(path, encoding="utf-8") as handle:
        return handle.read()


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("table", help="check the reference's table against matrix.yml")
    results = sub.add_parser("results", help="check a run's downloaded artifacts")
    results.add_argument("artifacts")
    results.add_argument("--candidate", required=True)
    early = sub.add_parser("early-access", help="check the early-access job's test ran and passed")
    early.add_argument("results")
    args = parser.parse_args(argv)

    if args.command == "early-access":
        # Before the table check: drift there fails pull requests, not the early-access run.
        problems = early_access_problems(args.results)
        for line in early_access_wider(args.results):
            print(f"::warning::{line}")
            summary = os.environ.get("GITHUB_STEP_SUMMARY")
            if summary:
                with open(summary, "a", encoding="utf-8") as handle:
                    handle.write(f"Wider than the ceilings predict: `{line}`\n")
        for problem in problems:
            print(f"FAIL: {problem}")
        return 1 if problems else 0

    names = cell_artifacts(read(WORKFLOW))
    labels = list(names)
    rows = table_rows(read(REFERENCE))
    problems = table_problems(labels, rows)
    if args.command == "results":
        found, lines = results_problems(args.artifacts, args.candidate, names, rows, skip_allowlist(read(SKIPS)))
        problems += found
        for line in lines:
            print(line)
    for problem in problems:
        print(f"FAIL: {problem}")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
