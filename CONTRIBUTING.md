# Contributing

Contributions are welcome; reviews happen when the maintainers have time, and no review or response
time is promised.

What the tool does, what it prints and what it refuses is in [docs/reference.md](docs/reference.md)
and is not repeated here.

## Build and test

Requires JDK 21 to run Gradle, and JDKs 11, 17 and 25 where Gradle's toolchain detection finds
them: the functional suite runs a test JVM on each. `-Pyoriwake.functional.testJvms=21` skips the
others for a local run. `-Pyoriwake.functional.forks=<n>` runs each functional suite in `<n>` test
JVMs at once, each with a TestKit home of its own; without it a suite runs in one. CI runs each
functional suite in shards by test class;
`-Pyoriwake.functional.shard=2/8 -Pyoriwake.functional.shardTable=linux` runs the same classes
as a CI job's shard 2 of 8, to reproduce one; without the table property every class hashes.
A new functional test class needs an entry in the shard table, `.github/functional-shards.json`, in
each Linux suite of its module: `python3 .github/test_ci.py` fails without one and prints the entry to
add. The supported matrix reads the same table on Linux and macOS, and one of its own on Windows
(`.github/matrix-cells.json` has each system's shards), where a class with no entry hashes until
`functional_shards.py table` next writes it from a matrix run's results.
A release's rehearsal runs the same shards (`release.yml`): a change to their number, tasks or table
goes into `verify.yml`, `release.yml` and, for a Gradle suite, `.github/matrix-cells.json` together, which
the same command checks.
`functionalTest --tests X` runs X on Gradle 8.14 only; add `:plugin:functionalTestGradle9 --tests X`
to run it on 9.x too.
`-Pyoriwake.functional.gradleVersion=<v>` runs `functionalTestGradle9` on another Gradle, and
`-Pyoriwake.functional.junitVersion=<v>` runs the newest-JUnit cases of `EngineSupportTest` on
another JUnit, either a pre-release, to try it before it is out.

The build runs on Gradle 8.14, the oldest Gradle the plugin supports, so the plugin compiles only
against what that Gradle offers; the 9.x line is tested through TestKit and the supported matrix.
The wrapper moves with that floor, and is revisited when Gradle 10 ends fixes for 8.x. CI turns off
setup-gradle's build capture, whose only effect here was a notice that 8.14 is out of date.

Linux jobs run `ubuntu-24.04` by name; they move to 26.04 after a `verify` and a `matrix` run on
it. setup-gradle's enhanced caching is used on purpose (free for public repositories, a cache entry
per job), so its log line is expected. Two Node deprecation notices stay until the release that
fixes each: DEP0005 from `actions/download-artifact` (actions/download-artifact#484) and DEP0040
from the setup-java that `oracle-actions/setup-java` v1.5.0 runs inside it.

```bash
./gradlew build              # compiles, runs unit and functional tests, validates the plugin
./gradlew :maven:functionalTest   # real Maven builds over fixtures, which build leaves out
python3 .github/test_ci.py   # the CI helper scripts' own tests
python3 scripts/test_central_bundle.py   # the Maven Central bundle script's own tests
python3 scripts/test_central_publish.py   # the wait for Maven Central's own tests
python3 scripts/test_same_build.py   # the same-build check's own tests; scripts/same_build.py runs the builds
python3 bench/scan_private.py --push   # before every push
python3 scripts/prove_guards.py --changed origin/main   # the guards your change can affect
```

`bench/scan_private.py --push` refuses references to the maintainers' private notes (their
identifiers, dates and documents) in what the push adds to `bench/`, `scripts/`, `docs/`,
`.github/` and this file, and in its commit messages; the `scan` workflow runs it on every pull request, its title and
body included. It also refuses the name of the maintainers' assistant in commit messages and pull
request text, except from a fork, whose label for an AI-assisted change may name it (below): from a
fork, run it as `python3 bench/scan_private.py --fork --push`.

`./gradlew build` and `./gradlew :maven:functionalTest` are the gate a pull request must pass. The
build includes the coverage gates; a change that lowers coverage below them fails it. CI runs the
part of it a change's paths can reach (`.github/ci.py scope`): a change only to `maven/` skips the
Gradle plugin's functional suites, one only to `plugin/` the Maven suite, each with that module's
shard table entries, and one that no suite reads runs neither. A change to documents alone
(top-level Markdown, `llms.txt`, changelog fragments, Markdown and images under `docs/`, Markdown
under `integrations/`) runs only the tests and guards that read the ones it changes;
`python3 .github/ci.py doc-tests` runs those tests. A test that starts to read a document joins the
lists in `.github/ci.py`, and `python3 .github/test_ci.py` fails until it does. A push to `main`
runs only what its pull request's run did not prove, when that run tested the same tree, or only the
tests that read documents, when nothing else changed since the last push run that passed (`.github/ci.py
reuse-on-push`), and all of it otherwise.

### Updating a dependency

`gradle/verification-metadata.xml` holds the SHA-256 of every file this build resolves, plugins and
POMs included, and Gradle refuses a file with other bytes, whichever repository or mirror serves it.
After changing a dependency's or a plugin's version, by hand or on a bot's pull request, run

```bash
python3 .github/pin_dependencies.py
```

and commit the file with the change. It downloads the build's dependencies anew, a few minutes, and
asks Maven Central, Google's mirror of Central and the Plugin Portal for each new file and pins it
only when they agree; it says what it added and removed, and why it refused. A file only the Portal
has, as some plugins are, is pinned from it alone, and the output says so. On a pull request that
already edits the file, add `--all`: every file is compared again. Never use Gradle's own
`--write-verification-metadata` alone: it pins whatever it was served. A build that forgot says
`Dependency verification failed`. The same failure with no version changed means that a repository
or a cache served other bytes: pin nothing, find out why.

A new Gradle version for the wrapper needs its `distributionSha256Sum` too:
`./gradlew wrapper --gradle-version <v> --gradle-distribution-sha256-sum <sum>`, the sum from
https://gradle.org/release-checksums/.

Not covered: sources and javadoc jars, which only an IDE asks for, and the fixture builds the
functional tests run, which ship nothing.

### Coverage

The plugin's gate counts the unit tests and both functional suites. The plugin's wiring and tasks
run only in the Gradle daemons TestKit starts, so the functional tasks give those daemons a copy of
the plugin's classes instrumented by JaCoCo, which report to the test JVM after every test class
(`plugin/build/jacoco/daemon-<task>/`). The agent's gate counts its unit tests, the scripted
capture JVMs of `CaptureCharacterizationTest`, and the JVMs `PremainCaptureTest` starts with the
agent attached, whose premain runs only there. The loaded-class file is written by a shutdown hook
that races JaCoCo's own dump at exit, so its lines count only on a run where that hook finishes
first, and the agent's minimum is read with them missed. Each minimum is the measured LINE ratio
floored to a whole percent, raised by the change whose tests raise it; the README badge states
both, and `.github/test_ci.py` fails when it disagrees with the build files.

`-Pyoriwake.functional.coverage=false` runs the functional suites without it, and without the gate,
for a quicker loop, though it saves little: on three functional classes run three times each way,
coverage on and off took the same time within the runs' spread (255-257 s and 256-259 s on an
Apple M1 Max). The guard harness, the matrix cells and CI's Windows jobs always run
without it, so the suites are also proved with nothing added to the daemons.

Coverage finds code no test executes. It proves no safety rule: each rule keeps its guard,
whatever its lines' coverage.

`samples/` holds small projects the functional tests and CI exercise; `fixtures/` holds test data.

`bench/` is the benchmark harness ([its README](bench/README.md)): each `bench/test_*.py` runs on its
own (`python3 bench/test_run.py`), and `python3 bench/run.py bench/projects/demo.toml` measures the
demo project, the quickest check that the harness works on a machine.

## The ordering

1. Never skip a test that should have run. Absolute.
2. Subject to 1, skip as many tests as possible.
3. Subject to 1 and 2, keep the overhead low.

A change that improves 2 or 3 and costs anything on 1 is rejected, not weighed. A skipped test that
should have run does not fail anything: it produces a smaller number and a green build, which is
what a correct selection produces too. So the bar for a change is not "the tests pass" but "if this
were wrong, what would tell us?"

## What a change to selection must prove

Any change to what is captured, what counts as changed, or what gets deselected:

- **Name how it could skip a test that should have run**, or say why it cannot. "Unlikely" is a
  yes.
- **Resolve every ambiguity toward running.** A rule that narrows on the absence of evidence must
  establish each of its conditions and force a full run the moment one cannot be established.
- **Come with a test that fails without the change.** Reintroduce the bug, watch the test fail,
  then apply the fix. A test that has never failed has not been shown to detect anything.
- **Keep empty and unknown apart.** "Nothing changed" may license a skip; "could not find out" must
  force a full run.
- **Be true on another OS and another repository layout.** A change set is input and need not come
  from the machine reading it; a Gradle project's name is not its directory.

A change that makes selection narrower deserves more suspicion, not less: fixes for silent skips
make the numbers worse.

## The guards

Each rule that keeps a test from being skipped has a guard: an entry in `scripts/prove_guards.py`
that puts the defect back into the source (a literal fragment and what replaces it), runs one
suite, and expects one named test to fail. A functional or Maven guard runs only the tests of its
class whose names hold that phrase, unmutated first and then mutated. A guard that no test catches means the rule is
unprotected, however green the build is.

```bash
python3 scripts/prove_guards.py --mode fast             # the cheap suites
python3 scripts/prove_guards.py --changed origin/main   # every guard your change can affect
python3 scripts/prove_guards.py --guard "<label>"       # one guard
python3 scripts/prove_guards.py --mode full --shard 3/20 # CI's shard 3 of 20 of every guard, to reproduce it
python3 scripts/prove_guards.py                         # every guard; what runs daily on main and in each release check
python3 scripts/test_prove_guards.py                    # the harness's own tests, every anchor included
python3 scripts/test_guard_costs.py                     # the shard cost table's derivation and report
```

Each run prints one line per guard and a closing line saying how many it attempted out of how
many: `fired` with the test that failed is a pass; `NOTHING CAUGHT IT`, `this proves a different
test` and `NOT PROVED` (the suite broke, or failed before any mutation) fail the run. By default the
guards run in four worktrees under `sandbox/prove-guards/` and never write your tree; with
`--jobs 1` they mutate your tree in place, so do not edit while one runs.

On a pull request, CI runs fast mode and the guards the change can affect. A change that leaves
the guard machinery alone (`GUARD_MACHINERY` in `.github/ci.py`: the harness, its cost and shard
scripts, `guards.yml`, `bench/checkout.py`, `bench/progress.py` and `ci.py` itself; an edit only to
the guards' entries in `scripts/prove_guards.py` or to `scripts/guard_costs.json` leaves it alone) and either changes
`plugin/src/main`, `core/src/main`, `agent/src/main`, `maven/src/main` or `mcp/src/main`, or
reaches no suite the `verify` workflow runs (`bench/`, the guard harness's
tests, workflows other than `verify` and `guards`), runs only the guards it can affect, on as few
shards as their projected cost needs, and the benchmark's tests; one to those sources and the guard
machinery runs every guard. Every guard also runs each day on `main` when it moved since the last
green run of every guard (a red one names the commits since), and on dispatch in each release check.
Otherwise each of these runs in 20 shards of its
selected guards, balanced by the costs CI measured (`--shard I/20`, with the same `--mode` and `--changed` as the job, reproduces one; where CI took fewer shards, the job's name says how many), and a
check job under the job's name fails unless every guard the run selects fired in exactly one shard.
The costs are `scripts/guard_costs.json`. Every run's `--results` records each guard's seconds, and
both checks print each shard's projected and measured job and its margin to the job's limit, and
the every-guard check uploads the table its run measured as the `guard-costs` artifact; the release
check commits it
(`scripts/guard_costs.py derive` writes it from the shards' results). A separate check fails a
pull request that removes a guard, or changes its target, fragment, suite or expected test, or
takes a suite out of fast mode, until a maintainer approves it. A dispatch with `shards` (as `3,6`)
and `reuse` (an earlier dispatch's run id) runs only those every-guard shards and keeps the earlier
run's others, when only documents no check reads or workflows changed since; otherwise every shard
runs, and the run's summary says why.

**A new rule comes with its guard.** Add the entry to `MUTATIONS`: a label that says what breaks,
the source, a fragment that appears exactly once in it, its replacement, the suite, and a phrase
from the test that must fail (from its name for a Gradle suite, from its printed `FAIL:` line for a
Python one). Then run `--guard "<label>"` and watch it fire, before and after the rule lands.

## Pull requests

- Keep a pull request to one change.
- Say in the description what the change does to an existing map: left alone, repaired on the next
  build, or discarded (see [Upgrading and your map](docs/reference.md#upgrading-and-your-map)). It
  goes into a file of its own, `changelog.d/<branch name>.md`, which the release joins into
  [CHANGELOG.md](CHANGELOG.md): see [changelog.d/README.md](changelog.d/README.md). CI checks the
  file's format.
- No figures without the conditions that produced them: the project, the commit, what was
  measured against what.

## AI-assisted contributions

Welcome, and they must be labelled: a `Co-Authored-By` trailer or a note in the pull request saying
which tool contributed. The same bar applies as to any other change. The private-reference scan
accepts that label in the commit messages and the pull request of a fork.

## Reporting a bug

A test that should have run and did not goes through the
[missed test form](https://github.com/zeuspizza/yoriwake/issues/new?template=missed-test.yml), which
asks for what reproduces it. Anything else goes through the
[bug report form](https://github.com/zeuspizza/yoriwake/issues/new?template=bug.yml).

Security issues go through [SECURITY.md](SECURITY.md), not the issue tracker.

## Native libraries

A library joins the [reviewed list](docs/reference.md#native-libraries) through the
[native library proposal](https://github.com/zeuspizza/yoriwake/issues/new?template=native-library.yml)
form. Each release compares every listed library with its latest major version
([RELEASING.md](RELEASING.md)), and one that moved gets a re-review issue. A re-review answers the
form's questions again against the new major's native sources, then records one outcome:

- **keep**: nothing the native code opens, or how its path is chosen, changed; the reviewed version
  in the reference moves to the new one.
- **update**: the entry still holds with a change, such as a new loading class or file-name pattern
  in `ReviewedLibraries`; the reference's row says what the native code now opens, and its reviewed
  version and source link move to the new one.
- **remove**: the new version opens a path that can name a class file or a jar, other than one a
  test passes as data; the entry goes, and that library applies the wide rule from the release that
  drops it.

A keep only records the review, and a removal only widens selection. An update changes what is
trusted, so it is a change to selection and meets
[what a change to selection must prove](#what-a-change-to-selection-must-prove).

## Releases

How a version is cut, and how a fix reaches you: [RELEASING.md](RELEASING.md).

## Licence

Contributions are accepted under the [Apache License 2.0](LICENSE), the project's licence.
