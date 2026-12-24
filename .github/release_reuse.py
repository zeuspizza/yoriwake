"""Whether files built apart are the same bytes: a rehearsal's suite jobs against the files it
attests, and a tag's files against a green rehearsal's, so the tag may skip its suites.

A suite job of a rehearsal calls it before and after its suite, and a tag that tests in full after its
tests, with the listed hashes in `SUMS`:

    SUMS="$(cat SHA256SUMS)" python3 .github/release_reuse.py same --suite gradle|maven|unit

`same` compares the files this checkout built, the ones the suite read, with the release's list:
one missing, extra or different fails. Each suite compares the files its tests can read (`SUITES`).

release.yml calls the other two on a tag, after building the files of version `0.0.0-rehearsal` again
at the tagged commit:

    python3 .github/release_reuse.py decide <dir> <list> --head SHA --repo OWNER/NAME --record FILE
    python3 .github/release_reuse.py record <out> --head SHA --run URL [--reused FILE]

`decide` asks GitHub which runs of release.yml attested each listed file. A run qualifies when it
attested every one of them, ran the workflow at the commit it built, on `main` or a `release/*`
branch, and that commit is the tagged one or an ancestor of it whose difference from it is only
documentation: top-level Markdown, `docs/` and changelog fragments. The rehearsal attests only after
every suite passed on the files, and they are byte-identical, so its tests ran on this code. It
writes `decision=rehearsed` with the run, its commit and whether a doc the tests read changed; any
other answer, a failed lookup included, is `decision=full`, and it always exits 0.

`record` writes `tested-by.json`, the release's statement of which run tested its files, which the
release lists in SHA256SUMS so the tag's own attestation covers it.
"""

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from ci import CHECKED_DOCS  # noqa: E402

WORKFLOW = ".github/workflows/release.yml"
# A digest attested this often may have more attestations than one answer returns; the lookup then
# cannot tell whether a run attested it, and the tag tests in full.
LIMIT = 200
RUN = re.compile(r"https://github\.com/[\w.-]+/[\w.-]+/actions/runs/[0-9]+")
SHA = re.compile(r"[0-9a-f]{40}")
REHEARSAL_REF = re.compile(r"refs/heads/(?:main|release/[^\s]+)")


# What built each file of the release's list, by the shape of its name: the Gradle plugin's module,
# the Maven plugin's, or `None` for a file no suite reads: the init script, whose version line is
# written after the tests, and the record of the run itself. A file added to the release fits none
# until it gets a line here, and then every suite refuses the list.
REPOSITORY = "repository/"
GROUP = REPOSITORY + "io/github/zeuspizza/"
SBOM = re.compile(r"yoriwake-gradle-plugin-[^/]+\.cdx\.json")
LISTED = (
    (re.compile(re.escape(GROUP) + r"(?:yoriwake-gradle-plugin|yoriwake/io\.github\.zeuspizza\.yoriwake\.gradle\.plugin)/.+"),
     "plugin"),
    (re.compile(r"yoriwake-agent\.jar"), "plugin"),
    (SBOM, "plugin"),
    (re.compile(re.escape(GROUP) + r"yoriwake-maven-plugin/.+"), "maven"),
    (re.compile(r"yoriwake\.init\.gradle\.kts"), None),
    (re.compile(r"tested-by\.json"), None),
)
# Where each suite's job built the files its tests read: per module, the repository they were
# published to. The Maven suite resolves the plugin from a repository of its own.
SUITES = {
    "gradle": {"plugin": "plugin/build/local-repository"},
    "maven": {"maven": "maven/build/functional-repo"},
    "unit": {"plugin": "plugin/build/local-repository", "maven": "maven/build/local-repository"},
}
# What Gradle writes beside a published file, which the release does not list.
UNLISTED = re.compile(r".*\.(?:md5|sha1|sha256|sha512)|maven-metadata\.xml.*")
SUM = re.compile(r"([0-9a-f]{64})  (\S+)")


def listed_files(sums):
    """The release's list, `sha256sum`'s output, as {module: {name: hash}}. ValueError when a line is
    none of its lines, or names a file twice or one of no known kind, or a kind is missing: the list
    is cut or not the release's."""
    files, seen = {}, set()
    for line in sums.splitlines():
        match = SUM.fullmatch(line)
        if not match:
            raise ValueError(f"not a line of SHA256SUMS: {line!r}")
        digest, name = match.groups()
        kind = next((i for i, (shape, _) in enumerate(LISTED) if shape.fullmatch(name)), None)
        if kind is None:
            raise ValueError(f"{name}: no suite is said to read it, or not to (LISTED)")
        module = LISTED[kind][1]
        if name in files.setdefault(module, {}):
            raise ValueError(f"{name}: listed twice")
        files[module][name] = digest
        seen.add(kind)
    missing = [shape.pattern for i, (shape, _) in enumerate(LISTED) if i not in seen]
    if missing:
        raise ValueError(f"the list names no file like {', '.join(missing)}")
    return files


def built_files(module, repository, root):
    """{name in the release's list: path} of the files of `module` built under `root`."""
    built = {}
    top = os.path.join(root, repository)
    for directory, _, names in os.walk(top):
        for name in names:
            path = os.path.join(directory, name)
            if not UNLISTED.fullmatch(name):
                built[REPOSITORY + os.path.relpath(path, top).replace(os.sep, "/")] = path
    if module == "plugin":
        agent = os.path.join(root, "plugin", "build", "bundled-agent", "yoriwake-agent.jar")
        if os.path.isfile(agent):
            built["yoriwake-agent.jar"] = agent
        sboms = os.path.join(root, "plugin", "build", "sbom")
        for name in os.listdir(sboms) if os.path.isdir(sboms) else ():
            built[name] = os.path.join(sboms, name)
    return built


def sha256(path):
    with open(path, "rb") as handle:
        return hashlib.sha256(handle.read()).hexdigest()


def difference(suite, sums, root="."):
    """(why the files this checkout built for `suite` are not the listed ones, as lines; how many
    are the same)."""
    try:
        listed = listed_files(sums)
    except ValueError as error:
        return [str(error)], 0
    problems, same_files = [], 0
    for module, repository in SUITES[suite].items():
        built = built_files(module, repository, root)
        for name, digest in sorted(listed[module].items()):
            if name not in built:
                problems.append(f"{name}: listed, not built here")
                continue
            here = sha256(built[name])
            if here != digest:
                problems.append(f"{name}: built here as {here}, listed as {digest}")
            else:
                same_files += 1
        problems += [f"{name}: built here, not listed" for name in sorted(set(built) - set(listed[module]))]
    return problems, same_files


def same(args):
    problems, count = difference(args.suite, os.environ.get("SUMS", ""))
    for problem in problems:
        print(f"FAIL: {problem}", file=sys.stderr)
    if problems:
        return 1
    print(f"OK: the {count} files the {args.suite} suite reads are the listed ones, byte for byte")
    return 0


def is_documentation(path):
    """Top-level Markdown, anything under `docs/`, or a changelog fragment: nothing a build of the
    shipped files reads. A Markdown file anywhere else may be a resource or a test's input."""
    if not path or any(ord(c) < 0x20 or ord(c) == 0x7f for c in path):
        return False
    if "/" not in path:
        return path.endswith(".md")
    if path.startswith("docs/"):
        return True
    return path.startswith("changelog.d/") and path.count("/") == 1 and path.endswith(".md")


def git(*args):
    return subprocess.run(["git", *args], capture_output=True, text=True, check=True).stdout


def attesting_runs(path, repo):
    """The (run, commit) pairs whose release.yml attested this file on a rehearsal branch, at the
    commit the workflow ran; None when the answer cannot be trusted to be complete."""
    answer = subprocess.run(
        ["gh", "attestation", "verify", path, "--repo", repo, "--signer-workflow", f"{repo}/{WORKFLOW}",
         "--deny-self-hosted-runners", "--format", "json", "--limit", str(LIMIT)],
        capture_output=True, text=True)
    if answer.returncode != 0:
        print(f"{path}: no attestation: {answer.stderr.strip()[:300]}", file=sys.stderr)
        return set()
    attestations = json.loads(answer.stdout)
    if not isinstance(attestations, list):
        raise ValueError(f"{path}: the lookup's answer is not a list")
    if len(attestations) >= LIMIT:
        print(f"{path}: {len(attestations)} attestations, the lookup's limit; it may have missed one",
              file=sys.stderr)
        return None
    pairs = set()
    for attestation in attestations:
        certificate = attestation["verificationResult"]["signature"]["certificate"]
        source = certificate.get("sourceRepositoryDigest", "")
        signer = certificate.get("buildSignerDigest", "")
        ref = certificate.get("sourceRepositoryRef", "")
        run = re.sub(r"/attempts/[0-9]+$", "", certificate.get("runInvocationURI", ""))
        if (SHA.fullmatch(source) and signer == source and REHEARSAL_REF.fullmatch(ref)
                and RUN.fullmatch(run)):
            pairs.add((run, source))
    return pairs


def changed_paths(commit, head):
    return [p for p in git("diff", "--no-renames", "--name-only", "-z", commit, head).split("\0") if p]


def is_ancestor(commit, head):
    return subprocess.run(["git", "merge-base", "--is-ancestor", commit, head], capture_output=True).returncode == 0


def distance(commit, head):
    return int(git("rev-list", "--count", f"{commit}..{head}").strip())


def find_rehearsal(directory, files, head, repo):
    """The run whose rehearsal tested these files, its commit and the paths changed since; or None."""
    if not SHA.fullmatch(head):
        print(f"no commit to compare with: {head!r}", file=sys.stderr)
        return None
    common = None
    for name in files:
        path = os.path.join(directory, name)
        if not os.path.isfile(path):
            print(f"{name}: not built", file=sys.stderr)
            return None
        pairs = attesting_runs(path, repo)
        if pairs is None:
            return None
        print(f"{name}: attested by {sorted(run for run, _ in pairs) or 'no rehearsal'}", file=sys.stderr)
        common = pairs if common is None else common & pairs
        if not common:
            return None
    candidates = []
    for run, commit in common or ():
        if commit == head:
            candidates.append((0, run, commit, []))
        elif is_ancestor(commit, head):
            candidates.append((distance(commit, head), run, commit, changed_paths(commit, head)))
        else:
            print(f"{run}: its commit {commit} is not an ancestor of {head}", file=sys.stderr)
    for _, run, commit, paths in sorted(candidates):
        refused = [p for p in paths if not is_documentation(p)]
        if refused:
            print(f"{run}: changed since its commit beyond the docs: {refused[:5]!r}", file=sys.stderr)
            continue
        return run, commit, paths
    return None


def code_span(text):
    return "`` " + text.replace("`", "'") + " ``"


def write_outputs(path, values):
    """Each key checked against its pattern first, `decision` last: anything else is the full build."""
    patterns = {"run": RUN, "commit": SHA, "checked_docs": re.compile(r"true|false")}
    if values.get("decision") == "rehearsed" and all(p.fullmatch(values.get(k, "")) for k, p in patterns.items()):
        lines = [f"{k}={values[k]}" for k in patterns] + ["decision=rehearsed"]
    else:
        lines = ["decision=full"]
    with open(path, "a", encoding="utf-8") as handle:
        handle.write("".join(line + "\n" for line in lines))
    return lines[-1]


def decide(args):
    with open(args.list, encoding="utf-8") as handle:
        files = [line for line in handle.read().splitlines() if line]
    found = None
    try:
        if len(files) > 2:
            found = find_rehearsal(args.dir, files, args.head, args.repo)
        else:
            print(f"only {len(files)} files to compare", file=sys.stderr)
    except Exception as error:  # the lookup never fails the job: anything unexpected is the full build
        print(f"lookup failed: {error!r}", file=sys.stderr)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    output = os.environ.get("GITHUB_OUTPUT", os.devnull)
    if not found:
        decision = write_outputs(output, {"decision": "full"})
        if summary:
            with open(summary, "a", encoding="utf-8") as handle:
                handle.write(f"Tests run in full: no green rehearsal of this commit, or of an earlier one differing "
                             f"only in docs, attested all {len(files)} files of this commit's `0.0.0-rehearsal` build.\n")
        print(decision)
        return 0
    run, commit, paths = found
    checked = any(p in CHECKED_DOCS for p in paths)
    digests = {}
    for name in files:
        with open(os.path.join(args.dir, name), "rb") as handle:
            digests[name] = hashlib.sha256(handle.read()).hexdigest()
    with open(args.record, "w", encoding="utf-8") as handle:
        json.dump({"tested_by": run, "tested_commit": commit, "changed_since_tested": paths,
                   "compared_0.0.0-rehearsal_files": digests}, handle, indent=2)
    decision = write_outputs(output, {"decision": "rehearsed", "run": run, "commit": commit,
                                      "checked_docs": "true" if checked else "false"})
    if summary:
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write(f"Tests not run again: {run} at {commit} attested each of the {len(files)} files of this "
                         "commit's `0.0.0-rehearsal` build after its tests passed.\n")
            if paths:
                handle.write("\nChanged since, docs only" + (", with the tests that read them run here" if checked
                                                             else "") + ":\n\n")
                handle.write("".join(f"- {code_span(p)}\n" for p in paths))
    print(decision)
    return 0


def record(args):
    """The reused rehearsal's record when there is one, else this run tested the files itself."""
    tested = {"tested_by": args.run, "tested_commit": args.head, "changed_since_tested": []}
    if args.reused:  # empty when this run tested the files itself
        with open(args.reused, encoding="utf-8") as handle:
            tested = json.load(handle)
    with open(args.out, "w", encoding="utf-8") as handle:
        json.dump({"built_commit": args.head, **tested}, handle, indent=2)
        handle.write("\n")
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0])
    commands = parser.add_subparsers(dest="command", required=True)
    d = commands.add_parser("decide")
    d.add_argument("dir")
    d.add_argument("list")
    d.add_argument("--head", required=True)
    d.add_argument("--repo", required=True)
    d.add_argument("--record", required=True)
    r = commands.add_parser("record")
    r.add_argument("out")
    r.add_argument("--head", required=True)
    r.add_argument("--run", required=True)
    r.add_argument("--reused")
    s = commands.add_parser("same")
    s.add_argument("--suite", required=True, choices=sorted(SUITES))
    args = parser.parse_args(argv)
    if args.command == "same":
        return same(args)
    return decide(args) if args.command == "decide" else record(args)


if __name__ == "__main__":
    sys.exit(main())
